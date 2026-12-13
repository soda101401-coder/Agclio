package ai.antigem.ui.agents

import ai.antigem.core.resources.R
import ai.antigem.data.agent.acp.AcpChatBackend
import ai.antigem.data.agent.acp.AcpProvider
import ai.antigem.data.local.LinuxBrowserBridge
import ai.antigem.data.local.LocalPtySession
import ai.antigem.data.local.LocalTerminalManager
import ai.antigem.data.local.RuntimeEnvironmentType
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.QuotaGreen
import ai.antigem.ui.cloud.OnAppResume
import ai.antigem.ui.components.AcpAgentIcon
import ai.antigem.ui.components.LocalTerminalContent
import ai.antigem.ui.components.openAgentSignInBrowser
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsDangerRow
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsTextFieldColors
import ai.antigem.ui.settings.AutoOpenAgentSignIn
import ai.antigem.ui.settings.SettingsContentCard
import ai.antigem.ui.settings.SettingsSheet
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsMorphingContent

@Composable
internal fun AcpDeleteProviderDialog(
    provider: AcpProvider,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val isManaged = !provider.managedInstallDir.isNullOrBlank()
    DsConfirmDialog(
        title = if (isManaged) "卸载并移除 ${provider.name}？" else "移除 ${provider.name}？",
        message = if (isManaged) "将删除该 ACP 智能体的本地安装文件并移除配置，之后可随时重新一键安装。"
        else "历史会话保留注册时的 Provider 配置。",
        confirmLabel = if (isManaged) "卸载并移除" else "移除",
        dismissLabel = "取消",
        destructive = true,
        onConfirm = onConfirm,
        onDismiss = onDismiss,
    )
}

@Composable
internal fun AcpEditProviderDialog(
    custom: AcpProvider,
    expandAdvanced: Boolean,
    onSave: (AcpProvider) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by remember(custom.id) { mutableStateOf(custom.name) }
    var commandLine by remember(custom.id) { mutableStateOf(formatAcpCommandLine(custom.command)) }
    var directory by remember(custom.id) { mutableStateOf(custom.directory) }
    var environment by remember(custom.id) { mutableStateOf(custom.environment.entries.joinToString("\n") { "${it.key}=${it.value}" }) }
    var mcp by remember(custom.id) { mutableStateOf(custom.mcpServers.takeIf { it.isNotEmpty() }?.toString().orEmpty()) }
    var showAdvanced by remember(custom.id, expandAdvanced) {
        mutableStateOf(expandAdvanced || custom.directory.isNotBlank() || custom.environment.isNotEmpty() || custom.mcpServers.isNotEmpty())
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
        onDismiss = onDismiss,
        onConfirm = {
            val command = parsedCommand ?: return@DsConfirmDialog
            val overrides = lines.associate { it.substringBefore('=') to it.substringAfter('=') }
            onSave(
                custom.copy(
                    name = name.trim(),
                    command = command,
                    directory = directory.trim(),
                    environment = overrides,
                    usesAgyAccount = custom.usesAgyAccount && command == custom.command && overrides == custom.environment,
                    mcpServers = servers ?: JsonArray(emptyList()),
                )
            )
        }
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            DsTextField(
                value = name,
                onValueChange = { name = it },
                label = "名称",
                modifier = Modifier.fillMaxWidth(),
                placeholder = "例如 Gemini CLI",
                colors = dsTextFieldColors(dsGroupedCardColor())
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
                colors = dsTextFieldColors(dsGroupedCardColor())
            )
            DsSettingsGroup(1) {
                DsSettingsRow(
                    title = "高级选项",
                    subtitle = "工作目录 / 环境变量 / MCP",
                    icon = DsRoundedIcons.Settings,
                    expanded = showAdvanced,
                    onClick = { showAdvanced = !showAdvanced }
                )
            }
            DsExpandableContent(expanded = showAdvanced) {
                Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                    DsTextField(value = directory, onValueChange = { directory = it }, label = "工作目录（可选）", modifier = Modifier.fillMaxWidth(), placeholder = "例如 /sdcard/Projects", colors = dsTextFieldColors(dsGroupedCardColor()))
                    DsTextField(value = environment, onValueChange = { environment = it }, label = "环境变量，每行 NAME=value", singleLine = false, modifier = Modifier.fillMaxWidth(), placeholder = "NAME=value", colors = dsTextFieldColors(dsGroupedCardColor()))
                    DsTextField(value = mcp, onValueChange = { mcp = it }, label = "MCP servers（ACP JSON 数组，可选）", singleLine = false, modifier = Modifier.fillMaxWidth(), placeholder = "例如 [{\"name\":\"fs\",\"command\":\"...\"}]", colors = dsTextFieldColors(dsGroupedCardColor()))
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AcpAccountDialog(
    provider: AcpProvider,
    backend: AcpChatBackend,
    onDismiss: () -> Unit,
    onConfigureEnv: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val runtime by remember(context) { RuntimeEnvironments.observeCurrent(context) }
        .collectAsState(initial = RuntimeEnvironments.current(context))
    var probe by remember(provider.id, runtime.id) { mutableStateOf(backend.cachedProbe(runtime.id, provider.id)) }
    var operation by remember(provider.id) { mutableStateOf<Job?>(null) }
    var busy by remember(provider.id) { mutableStateOf(probe == null) }
    var signingIn by remember(provider.id) { mutableStateOf(false) }
    var pendingResumeRefresh by remember(provider.id, runtime.id) { mutableStateOf(false) }
    var loginAttempt by remember(provider.id) { mutableStateOf<String?>(null) }
    var busyLabel by remember(provider.id) { mutableStateOf("正在检测 ACP 握手与登录状态…") }
    var error by remember(provider.id) { mutableStateOf<String?>(null) }
    var loginUrl by remember(provider.id) { mutableStateOf<String?>(null) }
    var bridgeOpenedUrl by remember(provider.id) { mutableStateOf<String?>(null) }
    var terminal by remember(provider.id) { mutableStateOf<LocalPtySession?>(null) }

    val canTerminal = runtime.isInstalled && runtime.capabilities.supportsPty && runtime.supportsStdio &&
        !AuthPreferences.currentRemoteMode &&
        runtime.identity.type in setOf(RuntimeEnvironmentType.TERMUX, RuntimeEnvironmentType.INDEPENDENT_LINUX)

    LaunchedEffect(provider.id, signingIn) {
        if (!signingIn) return@LaunchedEffect
        LinuxBrowserBridge.openEvents.collect { event ->
            loginUrl = event.url
            if (event.openedByBridge) {
                bridgeOpenedUrl = event.url
            }
        }
    }

    AutoOpenAgentSignIn(
        attempt = loginAttempt,
        url = loginUrl,
        enabled = signingIn && (bridgeOpenedUrl == null || bridgeOpenedUrl != loginUrl),
    )

    fun launchAction(
        label: String,
        isSignIn: Boolean = false,
        block: suspend () -> Unit,
    ) {
        operation?.cancel()
        busy = true
        signingIn = isSignIn
        loginAttempt = if (isSignIn) UUID.randomUUID().toString() else null
        busyLabel = label
        error = null
        if (isSignIn) {
            loginUrl = null
            bridgeOpenedUrl = null
        }
        operation = scope.launch {
            try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = failure.message ?: "无法连接到 ${provider.name}"
            } finally {
                busy = false
                signingIn = false
                loginAttempt = null
            }
        }
    }

    fun refreshProbe(forceHandshake: Boolean = true) {
        launchAction("正在检测 ACP 握手与登录状态…") {
            probe = if (forceHandshake) backend.probe(provider) else backend.refreshProviderAuth(provider)
        }
    }

    fun openTerminalLogin(method: AcpChatBackend.AuthMethod?) = launchAction("正在启动登录终端…") {
        val selected = RuntimeEnvironments.current(context)
        val cmd = backend.buildTerminalLoginCommand(selected, provider, method)
        val sessionId = "acp-login-${provider.id}-${UUID.randomUUID()}"
        val workdir = provider.directory.takeIf { it.startsWith("/") }
            ?: selected.projectsPath.takeIf { it.startsWith("/") }
            ?: selected.homePath
        terminal = LocalTerminalManager.openDedicatedSession(
            context = context.applicationContext,
            id = sessionId,
            title = "${provider.name} 登录",
            tmuxSessionName = sessionId,
            workingDirectory = workdir,
            command = cmd,
            localRuntime = selected,
        )
    }

    LaunchedEffect(provider.id, runtime.id) {
        refreshProbe(forceHandshake = probe == null)
    }
    OnAppResume {
        if (terminal == null) pendingResumeRefresh = true
    }
    LaunchedEffect(pendingResumeRefresh, busy, terminal) {
        if (pendingResumeRefresh && !busy && terminal == null) {
            pendingResumeRefresh = false
            refreshProbe(forceHandshake = false)
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            operation?.cancel()
            terminal?.close()
        }
    }

    val verLine = probe?.let { p ->
        listOfNotNull(p.version?.let { "v$it" }, "ACP v${p.protocol}").joinToString(" · ")
    } ?: "ACP 认证管理"

    SettingsSheet(
        title = "${provider.name} · 账号与登录",
        subtitle = verLine,
        leading = {
            AcpAgentIcon(
                registryId = provider.registryId,
                name = provider.name,
                iconUrl = provider.iconUrl,
            )
        },
        onDismiss = {
            operation?.cancel()
            terminal?.close()
            onDismiss()
        },
    ) {
        val info = probe
        val isAuthed = info?.authState.equals("authenticated", ignoreCase = true)
        val isUnauthed = info?.authState.equals("unauthenticated", ignoreCase = true)
        val accountPhase = when {
            busy && signingIn -> 0
            busy && info == null -> 1
            info != null -> 2
            else -> 3
        }

        // Slot 1: Live auth status
        DsMorphingContent(
            targetState = accountPhase,
            modifier = Modifier.fillMaxWidth(),
            label = "acp_account_dialog_state"
        ) { phase ->
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
            ) {
        when (phase) {
            0 -> {
                DsLoadingRow(busyLabel)
                DsExpandableContent(expanded = loginUrl != null) {
                    DsSettingsGroup(2) { idx ->
                        when (idx) {
                            0 -> DsSettingsRow(
                                title = "打开浏览器授权页面",
                                icon = DsRoundedIcons.External,
                                showChevron = true,
                                onClick = { loginUrl?.let { openAgentSignInBrowser(context, it) } },
                            )
                            else -> DsSettingsRow(
                                title = "复制授权链接",
                                icon = DsRoundedIcons.Copy,
                                showChevron = true,
                                onClick = {
                                    loginUrl?.let { url ->
                                        context.getSystemService(android.content.ClipboardManager::class.java)
                                            ?.setPrimaryClip(android.content.ClipData.newPlainText("ACP login URL", url))
                                    }
                                },
                            )
                        }
                    }
                }
                DsButton(
                    text = "取消",
                    kind = DsButtonKind.SECONDARY,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { operation?.cancel() }
                )
            }
            1 -> {
                DsLoadingRow(busyLabel)
                DsButton(
                    text = "取消",
                    kind = DsButtonKind.SECONDARY,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { operation?.cancel() }
                )
            }
            2 -> if (info != null) {
                DsExpandableContent(expanded = busy) {
                    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                        DsLoadingRow(busyLabel)
                        DsButton(
                            text = "取消",
                            kind = DsButtonKind.SECONDARY,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = { operation?.cancel() }
                        )
                    }
                }
            val stateText = when {
                isAuthed -> listOfNotNull("已登录", info.accountLabel).joinToString(" · ")
                isUnauthed -> "未登录"
                info.offersLogin -> "支持账号登录（状态待确认）"
                else -> "已就绪（或通过 API Key 环境变量认证）"
            }
            SettingsContentCard {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    if (isAuthed || isUnauthed) {
                        Box(
                            Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(if (isAuthed) QuotaGreen else MaterialTheme.colorScheme.error)
                        )
                    }
                    Text(
                        text = stateText,
                        style = AgclioDesign.typography.rowSubtitle,
                        color = when {
                            isAuthed -> QuotaGreen
                            isUnauthed -> MaterialTheme.colorScheme.error
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
            }

            val browserMethods = info.authMethods.filter { it.type == "agent" }
            val terminalMethods = if (canTerminal) info.authMethods.filter { it.type == "terminal" } else emptyList()
            val primaryBrowser = browserMethods.firstOrNull()?.takeIf { !isAuthed }

            // Single primary CTA allowed in unauthenticated state (Slot 1)
            if (primaryBrowser != null) {
                DsButton(
                    text = "浏览器登录：${primaryBrowser.name}",
                    kind = DsButtonKind.PRIMARY,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        launchAction(
                            label = "正在启动 ${primaryBrowser.name}，请在浏览器中完成登录…",
                            isSignIn = true,
                        ) {
                            probe = backend.signInProvider(provider, primaryBrowser.id) { url ->
                                scope.launch { loginUrl = url }
                            }
                            pendingResumeRefresh = !probe?.authState.equals("authenticated", ignoreCase = true)
                        }
                    }
                )
            }

            // Slot 2: All secondary auth, browser, terminal, env, and re-probe actions as unified rows
            val extraBrowserMethods = if (primaryBrowser != null) browserMethods.drop(1) else browserMethods
            val rows = buildList {
                extraBrowserMethods.forEach { method ->
                    add(
                        AcpRowAction(
                            title = "浏览器登录：${method.name}",
                            subtitle = method.description.takeIf { it.isNotBlank() },
                            icon = DsRoundedIcons.External,
                            onClick = {
                                launchAction(
                                    label = "正在启动 ${method.name}，请在浏览器中完成登录…",
                                    isSignIn = true,
                                ) {
                                    probe = backend.signInProvider(provider, method.id) { url ->
                                        scope.launch { loginUrl = url }
                                    }
                                    pendingResumeRefresh = !probe?.authState.equals("authenticated", ignoreCase = true)
                                }
                            },
                        )
                    )
                }
                terminalMethods.forEach { method ->
                    add(
                        AcpRowAction(
                            title = "终端登录：${method.name}",
                            subtitle = method.description.takeIf { it.isNotBlank() },
                            icon = DsRoundedIcons.Terminal,
                            onClick = { openTerminalLogin(method) },
                        )
                    )
                }
                if (!busy && loginUrl != null) {
                    add(
                        AcpRowAction(
                            title = "重新在浏览器打开登录链接",
                            icon = DsRoundedIcons.External,
                            onClick = { loginUrl?.let { openAgentSignInBrowser(context, it) } },
                        )
                    )
                }
                if (!busy && canTerminal) {
                    add(
                        AcpRowAction(
                            title = "在终端中手动登录",
                            icon = DsRoundedIcons.Terminal,
                            onClick = { openTerminalLogin(null) },
                        )
                    )
                }
                add(
                    AcpRowAction(
                        title = "API Key / 环境变量",
                        icon = DsRoundedIcons.Key,
                        onClick = onConfigureEnv,
                    )
                )
                add(
                    AcpRowAction(
                        title = "重新检测登录状态",
                        icon = DsRoundedIcons.Refresh,
                        enabled = !busy && terminal == null,
                        onClick = { refreshProbe() },
                    )
                )
            }
            if (rows.isNotEmpty()) {
                DsSettingsGroup(rows.size) { i ->
                    val item = rows[i]
                    DsSettingsRow(
                        title = item.title,
                        subtitle = item.subtitle,
                        icon = item.icon,
                        showChevron = true,
                        enabled = item.enabled,
                        onClick = item.onClick,
                    )
                }
            }
            }
            else -> {
                DsSettingsGroup(2) { idx ->
                    when (idx) {
                        0 -> DsSettingsRow(
                            title = "API Key / 环境变量",
                            icon = DsRoundedIcons.Key,
                            showChevron = true,
                            onClick = onConfigureEnv,
                        )
                        else -> DsSettingsRow(
                            title = "重新检测登录状态",
                            icon = DsRoundedIcons.Refresh,
                            showChevron = true,
                            enabled = terminal == null,
                            onClick = { refreshProbe() },
                        )
                    }
                }
            }
        }
            }
        }

        error?.let { err ->
            DsHintBanner(text = err, tone = DsStatusTone.DANGER)
        }

        // Slot 5: Danger Zone anchored at bottom
        var confirmSignOut by remember { mutableStateOf(false) }
        if (!signingIn && info?.canLogout == true && isAuthed) {
            DsDangerRow(
                label = "退出当前账号",
                detail = "需确认",
                icon = DsRoundedIcons.Logout,
                onClick = { confirmSignOut = true },
            )
        }
        if (confirmSignOut) {
            DsConfirmDialog(
                title = "退出当前账号？",
                message = "退出后需要重新完成账号授权。",
                confirmLabel = "退出",
                dismissLabel = "取消",
                destructive = true,
                onDismiss = { confirmSignOut = false },
                onConfirm = {
                    confirmSignOut = false
                    launchAction("正在退出登录…") {
                        probe = backend.signOutProvider(provider)
                    }
                }
            )
        }
    }

    terminal?.let { session ->
        fun closeTerminal() {
            session.close()
            terminal = null
            refreshProbe(forceHandshake = false)
        }
        DsBottomSheet(
            onDismiss = ::closeTerminal,
            skipPartiallyExpanded = true,
            modifier = Modifier.fillMaxSize(),
        ) {
            Column(Modifier.fillMaxSize()) {
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    LocalTerminalContent(
                        onClose = ::closeTerminal,
                        customSession = session,
                        showFloatingPill = false,
                        focusScreenMode = null,
                    )
                }
                DsButton(
                    text = "返回并验证登录",
                    onClick = ::closeTerminal,
                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                    kind = DsButtonKind.PRIMARY,
                )
            }
        }
    }
}
