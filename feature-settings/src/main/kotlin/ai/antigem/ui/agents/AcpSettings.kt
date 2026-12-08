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
import androidx.compose.runtime.LaunchedEffect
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
import ai.antigem.data.agent.acp.AcpCatalogEntry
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
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsSwitch
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.Icon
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
        if (agent != AgentKind.AGY) providers.filter {
            it.enabled && !it.usesAgyAccount
        }.take(2).forEach { add(it.id to it.name) }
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
    var catalog by remember { mutableStateOf<List<AcpCatalogEntry>>(emptyList()) }
    var showCatalog by remember { mutableStateOf(false) }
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

    LaunchedEffect(Unit) {
        if (!checking && discovered.isEmpty()) {
            runCatching {
                val result = backend.discover()
                discovered = result.providers
                catalog = result.catalog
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
                        if (agent != AgentKind.AGY) providers.filter {
                            it.enabled && !it.usesAgyAccount
                        }.take(2).forEach { add(it.id to it.name) }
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
                    var providerMenuOpen by remember(provider.id) { mutableStateOf(false) }
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = provider.name,
                                style = AntiGemDesign.typography.rowTitle,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (running > 0) {
                                Text(
                                    text = "$running 个运行会话",
                                    style = AntiGemDesign.typography.rowSubtitle,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        DsSwitch(
                            checked = provider.enabled,
                            onCheckedChange = { preferences.save(provider.copy(enabled = it)) }
                        )
                        Box {
                            DsIconButton(
                                icon = DsRoundedIcons.More,
                                label = provider.name,
                                onClick = { providerMenuOpen = true },
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            DsAnchoredPopup(
                                expanded = providerMenuOpen,
                                onDismissRequest = { providerMenuOpen = false },
                                fitContent = true
                            ) {
                                DsActionItem(
                                    text = { Text("验证连接") },
                                    leadingIcon = { Icon(DsRoundedIcons.Refresh, null) },
                                    enabled = !checking,
                                    onClick = {
                                        providerMenuOpen = false
                                        check {
                                            val result = backend.probe(provider)
                                            val auth = result.authState ?: if (result.offersLogin) "提供登录方式，当前账号未知" else "未报告登录状态"
                                            listOfNotNull(provider.name, result.version, "ACP v${result.protocol}", auth).joinToString(" · ")
                                        }
                                    }
                                )
                                DsActionItem(
                                    text = { Text("编辑") },
                                    leadingIcon = { Icon(DsRoundedIcons.Edit, null) },
                                    onClick = { providerMenuOpen = false; editing = provider }
                                )
                                if (running > 0) {
                                    DsActionItem(
                                        text = { Text("断开会话") },
                                        leadingIcon = { Icon(DsRoundedIcons.Stop, null) },
                                        onClick = { providerMenuOpen = false; backend.disconnectProvider(provider.id) }
                                    )
                                }
                                DsHairlineDivider()
                                DsActionItem(
                                    text = { Text("移除", color = AppColors.danger) },
                                    leadingIcon = { Icon(DsRoundedIcons.Delete, null, tint = AppColors.danger) },
                                    onClick = { providerMenuOpen = false; deleting = provider }
                                )
                            }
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
                    text = if (checking) "扫描中…" else "重新扫描本机",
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
                                catalog = result.catalog
                                val source = if (result.registryAvailable) "" else "（离线预设）"
                                "检测到 ${discovered.size} 个本机 ACP CLI$source"
                            }
                        }
                    }
                )
                DsButton(
                    text = if (showCatalog) "收起官方目录" else "官方目录 (${catalog.size})",
                    kind = DsButtonKind.SECONDARY,
                    minHeight = 36.dp,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        if (catalog.isEmpty() && !checking) {
                            check {
                                val result = backend.discover()
                                discovered = result.providers
                                catalog = result.catalog
                                showCatalog = true
                                if (result.registryAvailable) "已加载官方目录（${catalog.size} 个）" else "官方目录暂不可用"
                            }
                        } else {
                            showCatalog = !showCatalog
                        }
                    }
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
                Spacer(Modifier.height(10.dp))
                DsHairlineDivider()
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "已检测到本机 CLI（一键添加）",
                    style = AntiGemDesign.typography.sectionTitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(4.dp))
                newCandidates.forEachIndexed { idx, candidate ->
                    if (idx > 0) DsHairlineDivider()
                    ai.antigem.ui.designsystem.DsSettingsRow(
                        title = candidate.name,
                        subtitle = candidate.command.joinToString(" "),
                        trailingText = "一键添加",
                        showChevron = false,
                        onClick = {
                            val saved = candidate.copy(id = AcpPreferences.newId(), enabled = true)
                            preferences.save(saved)
                            check {
                                val result = backend.probe(saved)
                                val auth = result.authState ?: if (result.offersLogin) "需登录" else "已就绪"
                                listOfNotNull("已添加 ${saved.name}", result.version, "ACP v${result.protocol}", auth).joinToString(" · ")
                            }
                        }
                    )
                }
            }

            if (showCatalog && catalog.isNotEmpty()) {
                val catalogCandidates = catalog.filterNot { entry ->
                    entry.id == "agy" || providers.any { it.registryId == entry.id }
                }
                if (catalogCandidates.isNotEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    DsHairlineDivider()
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = "ACP 官方目录（支持 npx / uvx 按需启动）",
                        style = AntiGemDesign.typography.sectionTitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(4.dp))
                    catalogCandidates.forEachIndexed { idx, entry ->
                        val cmd = entry.localCommands.firstOrNull() ?: entry.packageCommand ?: return@forEachIndexed
                        if (idx > 0) DsHairlineDivider()
                        ai.antigem.ui.designsystem.DsSettingsRow(
                            title = entry.name,
                            subtitle = cmd.joinToString(" "),
                            trailingText = "添加",
                            showChevron = false,
                            onClick = {
                                val saved = AcpProvider(
                                    id = AcpPreferences.newId(),
                                    name = entry.name,
                                    command = cmd,
                                    registryId = entry.id,
                                )
                                preferences.save(saved)
                                status = "已添加 ${entry.name}，点击“验证连接”可立即测试握手"
                            }
                        )
                    }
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
        var name by remember(custom.id) { mutableStateOf(custom.name) }
        var commandLine by remember(custom.id) { mutableStateOf(formatAcpCommandLine(custom.command)) }
        var directory by remember(custom.id) { mutableStateOf(custom.directory) }
        var environment by remember(custom.id) { mutableStateOf(custom.environment.entries.joinToString("\n") { "${it.key}=${it.value}" }) }
        var mcp by remember(custom.id) { mutableStateOf(custom.mcpServers.takeIf { it.isNotEmpty() }?.toString().orEmpty()) }
        var showAdvanced by remember(custom.id) {
            mutableStateOf(custom.directory.isNotBlank() || custom.environment.isNotEmpty() || custom.mcpServers.isNotEmpty())
        }
        val parsedCommand = remember(commandLine) { parseAcpCommandLine(commandLine) }
        val servers = if (mcp.isBlank()) JsonArray(emptyList()) else runCatching { Json.parseToJsonElement(mcp) as? JsonArray }.getOrNull()
        val lines = environment.lineSequence().filter(String::isNotBlank).toList()
        val valid = servers != null && servers.all { it is JsonObject } && name.isNotBlank() && !parsedCommand.isNullOrEmpty() && parsedCommand.first().isNotBlank() &&
            (directory.isBlank() || directory.startsWith("/")) &&
            lines.all { it.substringBefore('=').matches(Regex("[A-Za-z_][A-Za-z0-9_]*")) && '=' in it }
        DsConfirmDialog(
            title = "自定义 ACP Provider",
            confirmLabel = "保存",
            dismissLabel = "取消",
            confirmEnabled = valid,
            onDismiss = { editing = null },
            onConfirm = {
                val command = parsedCommand ?: return@DsConfirmDialog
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
                DsTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = "名称",
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = "例如 Gemini CLI",
                    colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor())
                )
                DsTextField(
                    value = commandLine,
                    onValueChange = { commandLine = it },
                    label = "启动命令（自动拆参数）",
                    isError = parsedCommand == null,
                    supportingText = if (parsedCommand == null) stringResource(R.string.acp_invalid_command_format) else null,
                    singleLine = false,
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = "例如 gemini --acp 或 npx -y @kilocode/cli acp",
                    colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor())
                )
                DsButton(
                    text = if (showAdvanced) "收起高级选项" else "高级选项（工作目录 / 环境变量 / MCP）",
                    kind = DsButtonKind.TEXT,
                    onClick = { showAdvanced = !showAdvanced }
                )
                if (showAdvanced) {
                    DsTextField(value = directory, onValueChange = { directory = it }, label = "工作目录（可选）", modifier = Modifier.fillMaxWidth(), placeholder = "例如 /sdcard/Projects", colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor()))
                    DsTextField(value = environment, onValueChange = { environment = it }, label = "环境变量，每行 NAME=value", singleLine = false, modifier = Modifier.fillMaxWidth(), placeholder = "NAME=value", colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor()))
                    DsTextField(value = mcp, onValueChange = { mcp = it }, label = "MCP servers（ACP JSON 数组，可选）", singleLine = false, modifier = Modifier.fillMaxWidth(), placeholder = "例如 [{\"name\":\"fs\",\"command\":\"...\"}]", colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor()))
                }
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


internal fun formatAcpCommandLine(command: List<String>): String =
    command.joinToString(" ") { arg ->
        val slash = '\\'
        val doubleQuote = '"'
        val singleQuote = '\''
        if (arg.isEmpty() || arg.any { it.isWhitespace() || it == doubleQuote || it == singleQuote || it == slash }) {
            buildString {
                append(doubleQuote)
                arg.forEach { ch ->
                    if (ch == slash || ch == doubleQuote) append(slash)
                    append(ch)
                }
                append(doubleQuote)
            }
        } else arg
    }

internal fun parseAcpCommandLine(input: String): List<String>? {
    val result = mutableListOf<String>()
    val current = StringBuilder()
    val slash = '\\'
    val doubleQuote = '"'
    val singleQuote = '\''
    var quote: Char? = null
    var escape = false
    var tokenStarted = false
    fun finishToken() {
        if (tokenStarted) {
            result += current.toString()
            current.setLength(0)
            tokenStarted = false
        }
    }
    for (ch in input) {
        when {
            escape -> {
                current.append(ch)
                escape = false
            }
            ch == slash && quote != singleQuote -> {
                escape = true
                tokenStarted = true
            }
            quote != null -> {
                if (ch == quote) quote = null else current.append(ch)
            }
            ch == doubleQuote || ch == singleQuote -> {
                quote = ch
                tokenStarted = true
            }
            ch.isWhitespace() -> finishToken()
            else -> {
                current.append(ch)
                tokenStarted = true
            }
        }
    }
    if (quote != null || escape) return null
    finishToken()
    return result
}
