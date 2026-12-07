package ai.antigem.ui.codex

import ai.antigem.ui.components.openAgentSignInBrowser
import ai.antigem.ui.settings.AutoOpenAgentSignIn

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.ui.settings.AgentSettingAction
import ai.antigem.ui.settings.AgentCliPath
import ai.antigem.ui.settings.AgentModeSetting
import ai.antigem.ui.settings.SettingsDesign
import ai.antigem.ui.settings.AgentCatalogText
import ai.antigem.ui.designsystem.DsConfirmDialog
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Logout
import ai.antigem.theme.AntiGemDesign

import ai.antigem.ui.agents.agentStatusColor
import ai.antigem.theme.AppColors
import ai.antigem.ui.designsystem.SettingsRowItem
import ai.antigem.ui.designsystem.SettingsRowList



import ai.antigem.core.resources.R
import ai.antigem.ui.settings.SettingsContentCard
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.outlined.AccountCircle
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsMetricBar
import ai.antigem.ui.designsystem.DsStatusTone
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.data.agent.codex.CodexChatBackend
import ai.antigem.data.agent.codex.CodexLimitWindow
import ai.antigem.data.agent.codex.CodexPreferences
import ai.antigem.data.agent.codex.CodexState
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.local.LocalServerStatus
import ai.antigem.data.local.RustCodexRuntime
import ai.antigem.domain.model.AgentKind
import kotlinx.coroutines.launch

/** The pages of Settings → Codex (each opens from the Codex row list). */
enum class CodexSettingsPage(val titleRes: Int, val subtitleRes: Int) {
    ACCOUNT(R.string.claude_settings_screen_account, R.string.agent_settings_sign_in_with_chatgpt_or_sign_out),
    USAGE(R.string.codex_settings_screen_usage_limits, R.string.agent_settings_how_much_of_your_plan_s_limits_is_used_and_when_they_reset),
    CLOUD(R.string.codex_cloud_title, R.string.codex_cloud_scope),
    PERMISSIONS(R.string.app_permissions_dialog_permissions, R.string.agent_settings_what_codex_asks_before_acting_in_new_chats),
    MCP(R.string.agent_settings_mcp_servers, R.string.agent_settings_tools_codex_can_call_presets_and_your_own_servers),
    PLUGINS(R.string.android_dev_screen_plugins, R.string.agent_settings_install_plugins_from_codex_catalog_or_any_github_marketplace),
    SKILLS(R.string.agent_settings_skills, R.string.agent_settings_add_skills_from_github_update_or_remove_them),
    HOOKS(R.string.codex_hooks_title, R.string.codex_hooks_subtitle),
    FEATURES(R.string.codex_features_title, R.string.codex_features_subtitle),
    MEMORY(R.string.agent_settings_memory, R.string.agent_settings_memory),
    REMOTE_CONTROL(R.string.codex_remote_control_title, R.string.codex_remote_control_subtitle),
    RULES(R.string.codex_rules_title, R.string.codex_rules_subtitle),
    SERVER(R.string.codex_settings_screen_server_install, R.string.agent_settings_install_update_and_restart_codex)
}

/** Settings → Codex: one row per page, each with its current state. */
@Composable
fun CodexSettingsGroup(backend: CodexChatBackend, cardBg: Color, onOpen: (CodexSettingsPage) -> Unit) {
    val state by backend.state.collectAsState()
    val status by backend.status.collectAsState()
    val account by backend.account.collectAsState()
    val limits by backend.rateLimits.collectAsState()
    var mcp by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(Unit) {
        backend.refreshStatus()
        backend.mcpServerNames().onSuccess { mcp = it.size }
    }
    @Composable
    fun row(page: CodexSettingsPage, icon: androidx.compose.ui.graphics.vector.ImageVector, value: String? = null, valueColor: Color? = null) =
        SettingsRowItem(icon, AppColors.primary, stringResource(page.titleRes), value, valueColor,
            leading = if (page == CodexSettingsPage.ACCOUNT) {
                @Composable { ai.antigem.ui.components.AgentBrandLogo(ai.antigem.domain.model.AgentKind.CODEX, size = ai.antigem.ui.components.BrandLogoSizes.Settings) }
            } else null
        ) { onOpen(page) }
    SettingsRowList(
        cardBg = cardBg,
        groupLabels = listOf(
            stringResource(R.string.settings_group_account_service),
            "权限与扩展"
        ),
        groups = listOf(
            listOf(
                row(CodexSettingsPage.ACCOUNT, DsRoundedIcons.Account,
                    if (state == CodexState.READY && account != null) account?.plan?.replaceFirstChar { it.uppercase() }?.let { "$it 套餐" } ?: "已登录" else state.label,
                    agentStatusColor(state)),
                row(CodexSettingsPage.USAGE, DsRoundedIcons.Usage, limits?.primary?.let { "已用 ${it.usedPercent.toInt()}%" }),
                row(CodexSettingsPage.SERVER, DsRoundedIcons.Server,
                    if (state == CodexState.NOT_INSTALLED) state.label else status?.version ?: state.label,
                    agentStatusColor(state)),
                row(CodexSettingsPage.CLOUD, DsRoundedIcons.Cloud)
            ),
            listOf(
                row(CodexSettingsPage.PERMISSIONS, DsRoundedIcons.Security),
                row(CodexSettingsPage.MCP, DsRoundedIcons.Mcp, mcp?.takeIf { it > 0 }?.let { "$it 个服务" }),
                row(CodexSettingsPage.SKILLS, DsRoundedIcons.Skills),
                row(CodexSettingsPage.PLUGINS, DsRoundedIcons.Extensions),
                row(CodexSettingsPage.MEMORY, DsRoundedIcons.Memory)
            )
        ),
        collapsibleLabel = stringResource(R.string.settings_group_advanced),
        collapsibleItems = listOf(
            row(CodexSettingsPage.RULES, DsRoundedIcons.Security),
            row(CodexSettingsPage.HOOKS, DsRoundedIcons.Code),
            row(CodexSettingsPage.FEATURES, DsRoundedIcons.Extensions),
            row(CodexSettingsPage.REMOTE_CONTROL, DsRoundedIcons.Security)
        )
    )
}

/** One page of Settings → Codex. */
@Composable
fun CodexSettingsScreen(
    backend: CodexChatBackend,
    page: CodexSettingsPage = CodexSettingsPage.ACCOUNT,
    mcpThreadId: String? = null
) {
    if (page == CodexSettingsPage.REMOTE_CONTROL) {
        CodexRemoteControlPage(backend)
        return
    }
    if (page == CodexSettingsPage.CLOUD) {
        CodexCloudSettings(backend)
        return
    }
    if (page == CodexSettingsPage.MCP) {
        CodexMcpPage(backend, mcpThreadId)
        return
    }
    if (page == CodexSettingsPage.PLUGINS) {
        CodexPluginsPage(backend)
        return
    }
    if (page == CodexSettingsPage.RULES) {
        CodexRulesPage(backend)
        return
    }
    if (page == CodexSettingsPage.MEMORY) {
        val target = codexSettingsTarget(backend)
        val conversation by backend.currentConversation.collectAsState()
        androidx.compose.runtime.key(target, conversation?.id) { CodexNativeMemoryPage(backend) }
        return
    }
    if (page == CodexSettingsPage.FEATURES) {
        val target = codexSettingsTarget(backend)
        androidx.compose.runtime.key(target) { CodexFeaturesPage(backend, target) }
        return
    }
    if (page == CodexSettingsPage.HOOKS) {
        CodexHooksPage(backend)
        return
    }
    if (page == CodexSettingsPage.SKILLS) {
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(SettingsDesign.PageGutter),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            var inventoryRevision by remember { mutableStateOf(0) }
            val target = codexSettingsTarget(backend)
            val project by ai.antigem.data.daemon.IdeDaemonManager.activeProject.collectAsState()
            androidx.compose.runtime.key(target, project?.path) { CodexNativeSkillsPanel(backend, inventoryRevision, target) }
            ai.antigem.ui.settings.AgentSkillsPanel(AgentKind.CODEX, AppColors.primary) {
                inventoryRevision++
                backend.refreshSkills()
            }
        }
        return
    }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val state by backend.state.collectAsState()
    val status by backend.status.collectAsState()
    val account by backend.account.collectAsState()
    val limits by backend.rateLimits.collectAsState()
    val login by backend.login.collectAsState()
    val observedJob by backend.cliJob.collectAsState()
    val job = observedJob?.takeIf { ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint() }
    var loading by remember { mutableStateOf(false) }
    var restarting by remember { mutableStateOf(false) }
    val remote = ai.antigem.data.preferences.AuthPreferences.currentRemoteMode
    val runtime by remember(context) { ai.antigem.data.local.RuntimeEnvironments.observeCurrent(context) }
        .collectAsState(initial = ai.antigem.data.local.RuntimeEnvironments.current(context))
    val selectedJob by remember(runtime.id) { ai.antigem.data.local.LocalCliJobs.observeJob(runtime.id, "codex") }.collectAsState(initial = null)
    val nativeJobsAvailable = ai.antigem.data.local.LocalCliJobs.available(androidx.compose.ui.platform.LocalContext.current)
    val nativeJob = selectedJob?.takeIf { it.runtimeId == runtime.id && nativeJobsAvailable }
    val jobRunning = nativeJob?.running ?: (job?.running == true)
    val headless = !remote && runtime.identity.type == ai.antigem.data.local.RuntimeEnvironmentType.INDEPENDENT_LINUX
    var alternateLogin by remember(runtime.identity, remote) { mutableStateOf(false) }

    val managedLocal = RustCodexRuntime.managesLocal(context)
    val hostStatus by LocalServerManager.rustHostStatus.collectAsState()
    var waitingForHost by remember { mutableStateOf(false) }

    suspend fun reload() {
        loading = true
        try {
            backend.refreshStatus()
        } finally {
            loading = false
        }
    }
    // React to the new host status, not the old error when the user presses Start.
    LaunchedEffect(hostStatus) {
        if (waitingForHost && hostStatus is LocalServerStatus.Running) {
            waitingForHost = false
            reload()
        } else if (waitingForHost && hostStatus is LocalServerStatus.Error) {
            waitingForHost = false
        }
    }
    LaunchedEffect(runtime.id, remote) {
        backend.refreshCliJob()
        reload()
    }

    AutoOpenAgentSignIn(login?.loginId, login?.url, enabled = page == CodexSettingsPage.ACCOUNT)

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(SettingsDesign.PageGutter),
        verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)
    ) {
        // ---- account
        if (page == CodexSettingsPage.ACCOUNT) SettingsContentCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                ai.antigem.ui.components.AgentBrandLogo(agent = ai.antigem.domain.model.AgentKind.CODEX, size = ai.antigem.ui.components.BrandLogoSizes.Detail, tone = ai.antigem.ui.components.BrandLogoTone.BrandColor, contentDescription = "Codex")
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text("Codex", style = AntiGemDesign.typography.rowTitle)
                    Text(
                        when {
                            state == CodexState.READY && account != null -> listOfNotNull(account?.email, account?.plan?.replaceFirstChar { it.uppercase() }?.let { "$it 套餐" }).joinToString(" · ").ifBlank { "已登录" }
                            else -> state.label
                        },
                        style = AntiGemDesign.typography.rowSubtitle,
                        color = agentStatusColor(state)
                    )
                }
                DsIconButton(icon = DsRoundedIcons.Refresh, label = stringResource(R.string.agent_sheet_ui_refresh),
                    onClick = { scope.launch { reload() } }, enabled = !loading, loading = loading)
            }
            val l = login
            when {
                l != null -> {
                    Spacer(Modifier.height(10.dp))
                    val loginCode = l.code
                    if (loginCode != null) {
                        Text(stringResource(R.string.codex_settings_screen_open_the_link_sign_in_with_your), style = AntiGemDesign.typography.rowSubtitle)
                        SelectionContainer {
                            Text(loginCode, fontSize = 26.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.padding(vertical = 8.dp))
                        }
                    } else {
                        Text(stringResource(R.string.codex_settings_screen_finish_signing_in_in_your_browser_codex), style = AntiGemDesign.typography.rowSubtitle)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        DsButton(
                            text = stringResource(R.string.codex_settings_screen_open_sign_in_page),
                            onClick = { openAgentSignInBrowser(context, l.url) },
                            kind = DsButtonKind.PRIMARY
                        )
                        Spacer(Modifier.width(8.dp))
                        DsButton(
                            text = stringResource(R.string.accounts_ui_cancel),
                            onClick = { backend.cancelLogin() },
                            kind = DsButtonKind.TEXT
                        )
                    }
                    Text(l.url, style = AntiGemDesign.typography.codeInline, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                state == CodexState.SIGNED_OUT -> {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        stringResource(R.string.codex_settings_screen_sign_in_with_the_chatgpt_account_whose),
                        style = AntiGemDesign.typography.rowSubtitle
                    )
                    Spacer(Modifier.height(10.dp))
                    val useDeviceCode = remote || (headless != alternateLogin)
                    DsButton(
                        text = stringResource(R.string.claude_settings_screen_sign_in),
                        onClick = {
                            backend.startLogin(deviceCode = useDeviceCode)
                        },
                        kind = DsButtonKind.PRIMARY
                    )
                    Text(
                        if (useDeviceCode) stringResource(R.string.codex_settings_screen_use_a_code)
                        else stringResource(R.string.codex_settings_screen_sign_in_with_chatgpt),
                        style = AntiGemDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 6.dp)
                    )
                    if (!remote) DsButton(
                        text = stringResource(if (useDeviceCode) R.string.codex_settings_screen_sign_in_with_chatgpt
                            else R.string.codex_settings_screen_use_a_code),
                        onClick = { alternateLogin = !alternateLogin },
                        kind = DsButtonKind.TEXT
                    )
                }
                state == CodexState.READY && account != null -> {
                    Spacer(Modifier.height(8.dp))
                    AgentSettingAction(stringResource(R.string.accounts_ui_sign_out), DsRoundedIcons.Logout, destructive = true) { backend.logout() }
                }
                state == CodexState.NOT_INSTALLED -> {
                    Spacer(Modifier.height(8.dp))
                    AgentSettingAction(stringResource(R.string.codex_settings_screen_install_codex), DsRoundedIcons.Download,
                        enabled = !jobRunning, busy = jobRunning) { backend.startCliJob("install") }
                }
                state != CodexState.READY && state != CodexState.CHECKING -> {
                    Spacer(Modifier.height(8.dp))
                    val failure = (hostStatus as? LocalServerStatus.Error)?.message.takeIf { managedLocal }
                        ?: status?.error
                    failure?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
                    if (managedLocal && hostStatus !is LocalServerStatus.Running) {
                        DsButton(
                            text = stringResource(R.string.servers_settings_screen_start),
                            kind = DsButtonKind.PRIMARY,
                            enabled = !loading && !waitingForHost && hostStatus !is LocalServerStatus.Starting && hostStatus !is LocalServerStatus.Stopping,
                            onClick = {
                                waitingForHost = true
                                LocalServerManager.startRustHost(context)
                            }
                        )
                    } else {
                        DsButton(
                            text = stringResource(R.string.agent_sheet_ui_refresh),
                            kind = DsButtonKind.PRIMARY,
                            enabled = !loading,
                            loading = loading,
                            onClick = { scope.launch { reload() } }
                        )
                    }
                }
            }
            ai.antigem.ui.settings.AgentCliJobFeedback(job?.kind, jobRunning, job?.exit_code, job?.log.orEmpty(), agent = "codex", local = nativeJob)
        }

        // ---- usage
        if (page == CodexSettingsPage.USAGE) {
            LaunchedEffect(Unit) { backend.refreshRateLimits() }
            SettingsContentCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.codex_settings_screen_usage_limits), style = AntiGemDesign.typography.rowTitle)
                        (limits?.plan ?: account?.plan)?.let {
                            Text(stringResource(R.string.codex_settings_screen_plan_every_codex_model_counts_toward_the, (it.replaceFirstChar { c -> c.uppercase() }).toString()),
                                style = AntiGemDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    DsIconButton(icon = DsRoundedIcons.Refresh, label = stringResource(R.string.agent_sheet_ui_refresh), onClick = { scope.launch { backend.refreshRateLimits() } })
                }
                Spacer(Modifier.height(8.dp))
                val lim = limits
                when {
                    lim == null -> Text(
                        if (state == CodexState.READY) stringResource(R.string.codex_settings_screen_no_usage_information_yet) else stringResource(R.string.codex_settings_screen_sign_in_to_codex_to_see_your),
                        style = AntiGemDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    lim.primary == null && lim.secondary == null -> Text(stringResource(R.string.codex_settings_screen_no_limits_reported_for_this_account), style = AntiGemDesign.typography.rowSubtitle)
                    else -> {
                        lim.primary?.let { LimitRow(it) }
                        lim.secondary?.let { Spacer(Modifier.height(10.dp)); LimitRow(it) }
                    }
                }
            }
        }

        // ---- approvals for new chats
        if (page == CodexSettingsPage.PERMISSIONS) {
            CodexPermissionProfilesPanel(backend)
        }

        // ---- server
        if (page == CodexSettingsPage.SERVER) SettingsContentCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                ai.antigem.ui.components.AgentBrandLogo(agent = ai.antigem.domain.model.AgentKind.CODEX, size = ai.antigem.ui.components.BrandLogoSizes.Detail, tone = ai.antigem.ui.components.BrandLogoTone.BrandColor, contentDescription = "Codex")
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text("Codex", style = AntiGemDesign.typography.rowTitle)
                    Text(listOfNotNull(status?.version, if (status?.running == true) "运行中" else state.label).joinToString(" · "),
                        style = AntiGemDesign.typography.rowSubtitle, color = agentStatusColor(state))
                }
                DsIconButton(icon = DsRoundedIcons.Refresh, label = stringResource(R.string.agent_sheet_ui_refresh),
                    onClick = { scope.launch { reload() } }, enabled = !loading, loading = loading)
            }
            AgentCliPath(status?.binary)
            if (managedLocal) {
                var sharedRequested by remember { mutableStateOf(RustCodexRuntime.sharedTuiRequested(context)) }
                var confirmShared by remember { mutableStateOf(false) }
                ai.antigem.ui.designsystem.DsHairlineDivider()
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("共享 App Server（实验）", style = AntiGemDesign.typography.rowTitle)
                        Text(
                            "官方 TUI 与图形界面连接同一服务，修改后须手动重启 Codex。",
                            style = AntiGemDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    ai.antigem.ui.designsystem.DsSwitch(
                        checked = sharedRequested,
                        enabled = !restarting && !jobRunning,
                        onCheckedChange = { confirmShared = true }
                    )
                }
                if (confirmShared) DsConfirmDialog(
                    title = if (sharedRequested) "关闭共享模式" else "启用共享模式",
                    message = "仅保存下次启动的配置，不会立即重启或终止任务。若当前 CLI 不支持官方 Socket / Proxy，请关闭此模式。",
                    confirmLabel = "保存", dismissLabel = "取消",
                    onDismiss = { confirmShared = false },
                    onConfirm = {
                        confirmShared = false
                        val next = !sharedRequested
                        RustCodexRuntime.setSharedTuiRequested(context, next)
                        sharedRequested = next
                    })
            }
            if (state == CodexState.NOT_INSTALLED) {
                Spacer(Modifier.height(8.dp))
                Text(
                    if (status?.termux_package == true) stringResource(R.string.codex_settings_screen_codex_is_not_installed_on_this_phone)
                    else stringResource(R.string.codex_settings_screen_codex_is_not_installed_on_the_server),
                    style = AntiGemDesign.typography.rowSubtitle
                )
            }
            Spacer(Modifier.height(10.dp))
            var confirmRestart by remember { mutableStateOf(false) }
            val managedVersion = if (nativeJobsAvailable) ai.antigem.ui.settings.managedCliVersion("codex", runtime.id,
                nativeJob?.inventoryRevision ?: 0L) else null
            val installed = status?.installed == true || managedVersion != null
            if (nativeJobsAvailable || status?.installed == true || (!installed && state == CodexState.NOT_INSTALLED)) {
                if (installed) {
                    ai.antigem.ui.settings.AgentCliUpdateAction("codex", runtime, managedVersion?.takeUnless { it == "已安装" } ?: status?.version,
                        enabled = !jobRunning && !restarting, busy = jobRunning, revision = nativeJob?.inventoryRevision ?: job?.exit_code) {
                        backend.startCliJob("update")
                    }
                } else {
                    AgentSettingAction(stringResource(R.string.codex_settings_screen_install_codex), DsRoundedIcons.Download,
                        enabled = !jobRunning && !restarting, busy = jobRunning) {
                        backend.startCliJob("install")
                    }
                }
                if (status?.installed == true) {
                    AgentSettingAction(stringResource(R.string.codex_settings_screen_restart), DsRoundedIcons.Refresh,
                        enabled = !restarting && !jobRunning, busy = restarting) { confirmRestart = true }
                }
            }
            if (confirmRestart) DsConfirmDialog(
                title = stringResource(R.string.codex_settings_screen_restart),
                message = stringResource(R.string.codex_settings_screen_restarting_ends_replies_that_are_running_codex),
                confirmLabel = stringResource(R.string.codex_settings_screen_restart),
                dismissLabel = stringResource(R.string.accounts_ui_cancel),
                onDismiss = { confirmRestart = false },
                onConfirm = {
                    confirmRestart = false
                    restarting = true
                    backend.restartServer { err ->
                        restarting = false
                        ai.antigem.ui.components.AppToastHelper.showToast(
                            err?.let { "无法重启：$it" } ?: "Codex 已重启",
                            if (err == null) ai.antigem.ui.components.ChatToastType.SUCCESS else ai.antigem.ui.components.ChatToastType.ERROR)
                    }
                })
            ai.antigem.ui.settings.AgentCliJobFeedback(job?.kind, jobRunning, job?.exit_code, job?.log.orEmpty(), agent = "codex", local = nativeJob)
            status?.error?.takeIf { state != CodexState.READY }?.let {
                Spacer(Modifier.height(6.dp))
                DsHintBanner(text = it, tone = DsStatusTone.DANGER)
            }
        }
    }
}

@Composable
private fun LimitRow(w: CodexLimitWindow) {
    val used = (w.usedPercent / 100.0).coerceIn(0.0, 1.0).toFloat()
    val window = w.windowMinutes?.let { m ->
        when {
            m >= 60 * 24 * 7 && m % (60 * 24) == 0L -> "${m / (60 * 24)} 天额度"
            m >= 60 * 24 -> "${m / (60 * 24)} 天额度"
            m >= 60 -> "${m / 60} 小时额度"
            else -> "$m 分钟额度"
        }
    } ?: "额度"
    val resets = w.resetsAt?.let { s ->
        val left = s * 1000 - System.currentTimeMillis()
        if (left <= 0) "刚刚重置" else {
            val h = left / 3_600_000
            if (h >= 48) "还有 ${h / 24} 天重置" else if (h >= 1) "还有 $h 小时重置" else "还有 ${left / 60_000} 分钟重置"
        }
    }
    val tone = when {
        used >= 0.9f -> DsStatusTone.DANGER
        used >= 0.7f -> DsStatusTone.WARNING
        else -> DsStatusTone.SUCCESS
    }
    DsMetricBar(
        label = window,
        value = stringResource(R.string.codex_settings_screen_used, (w.usedPercent.toInt()).toString()),
        fraction = used.takeIf { it.isFinite() },
        tone = tone
    )
    resets?.let { Text(it, style = AntiGemDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 3.dp)) }
}

@Composable
private fun codexSettingsTarget(backend: CodexChatBackend): String {
    val context = LocalContext.current
    val runtime by remember(context) { ai.antigem.data.local.RuntimeEnvironments.observeCurrent(context) }
        .collectAsState(initial = ai.antigem.data.local.RuntimeEnvironments.current(context))
    val auth = remember(context) { ai.antigem.data.preferences.AuthPreferences.getInstance(context) }
    val remote by remember(auth) { auth.observeRemoteMode() }.collectAsState(initial = ai.antigem.data.preferences.AuthPreferences.currentRemoteMode)
    val endpoint by auth.agyBridgeHttpUrl.collectAsState(initial = ai.antigem.data.preferences.AuthPreferences.currentBridgeHttpUrl)
    return remember(runtime.id, remote, endpoint) { backend.mcpSettingsTarget() }
}

/** Official effective inventory; the shared panel handles file import/update/remove. */
@Composable
private fun CodexNativeSkillsPanel(backend: CodexChatBackend, inventoryRevision: Int, settingsTarget: String) {
    val scope = rememberCoroutineScope()
    var skills by remember { mutableStateOf<List<CodexChatBackend.NativeSkill>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    suspend fun reload() {
        busy = true
        error = null
        try {
            backend.nativeSkills(settingsTarget = settingsTarget).onSuccess { skills = it }.onFailure {
                skills = emptyList()
                error = it.message ?: "无法读取 Codex 原生技能"
            }
        } finally { busy = false }
    }
    LaunchedEffect(backend, inventoryRevision) { reload() }
    SettingsContentCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Codex 原生技能", style = AntiGemDesign.typography.rowTitle, modifier = Modifier.weight(1f))
            DsIconButton(icon = DsRoundedIcons.Refresh, label = "刷新", enabled = !busy,
                loading = busy, onClick = { scope.launch { reload() } })
        }
        error?.let { Text(it, style = AntiGemDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.error) }
        if (!busy && error == null && skills.isEmpty()) {
            Text("当前工作区没有发现技能", style = AntiGemDesign.typography.rowSubtitle)
        }
        skills.forEach { skill ->
            Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(AgentCatalogText.name(skill.name), style = AntiGemDesign.typography.rowTitle)
                    Text(listOfNotNull(skill.scope?.let(AgentCatalogText::name), skill.path).joinToString(" · "),
                        style = AntiGemDesign.typography.rowSubtitle, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (skill.description.isNotBlank()) Text(AgentCatalogText.description(skill.description),
                        style = AntiGemDesign.typography.rowSubtitle, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                Spacer(Modifier.width(8.dp))
                val enabled = skill.enabled
                DsButton(text = when (enabled) { true -> "停用"; false -> "启用"; null -> "未知" },
                    kind = DsButtonKind.OUTLINE, enabled = !busy && enabled != null,
                    onClick = {
                        if (!busy && enabled != null) {
                            busy = true
                            scope.launch {
                                try {
                                    backend.setNativeSkillEnabled(skill.path, !enabled, settingsTarget)
                                        .onSuccess { reload() }
                                        .onFailure { error = it.message ?: "无法修改技能状态" }
                                } finally { busy = false }
                            }
                        }
                    })
            }
        }
    }
}


/** Explicit inspection of native memory; content stays in this page and is not imported or sent. */
@Composable
private fun CodexNativeMemoryPage(backend: CodexChatBackend) {
    val scope = rememberCoroutineScope()
    var status by remember(backend) { mutableStateOf<CodexChatBackend.NativeMemoryStatus?>(null) }
    var summary by remember(backend) { mutableStateOf<CodexChatBackend.NativeMemorySummary?>(null) }
    var statusError by remember(backend) { mutableStateOf<String?>(null) }
    var summaryError by remember(backend) { mutableStateOf<String?>(null) }
    var settings by remember(backend) { mutableStateOf<CodexChatBackend.NativeMemorySettings?>(null) }
    var settingsNotice by remember(backend) { mutableStateOf<String?>(null) }
    var pendingSetting by remember(backend) { mutableStateOf<Pair<Boolean, Boolean>?>(null) }
    var shareSource by remember(backend) { mutableStateOf<CodexChatBackend.NativeMemorySummary?>(null) }
    var excerpt by remember(backend) { mutableStateOf("") }
    var shareNotice by remember(backend) { mutableStateOf<String?>(null) }
    var loading by remember(backend) { mutableStateOf(false) }
    val account by backend.account.collectAsState()
    LaunchedEffect(account) {
        status = null
        summary = null
        statusError = null
        summaryError = null
        settings = null
        settingsNotice = null
        pendingSetting = null
        shareSource = null
        excerpt = ""
        shareNotice = null
    }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(SettingsDesign.PageGutter),
        verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)
    ) {
        ai.antigem.ui.settings.SettingsSection(
            title = "原生记忆接口",
            footer = "记忆由 Codex 自己生成。通过官方配置接口管理生成与使用，不启动额外模型、不改写原生记忆文件。旧版 CLI 可能不支持。"
        ) {
            SettingsContentCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("原生记忆设置", style = AntiGemDesign.typography.rowTitle)
                        Text(
                            settings?.let { st ->
                                "功能：${when (st.featureEnabled) { true -> "已启用"; false -> "已停用"; null -> "未声明" }}"
                            } ?: "管理记忆使用与新会话生成",
                            style = AntiGemDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    DsButton(
                        text = "读取",
                        kind = DsButtonKind.OUTLINE,
                        minHeight = 36.dp,
                        enabled = !loading,
                        onClick = {
                            loading = true
                            settingsNotice = null
                            settings = null
                            scope.launch {
                                try {
                                    backend.nativeMemorySettings().onSuccess { settings = it }
                                        .onFailure { settingsNotice = it.message ?: "无法读取原生记忆设置。" }
                                } finally { loading = false }
                            }
                        }
                    )
                }
                settings?.let { state ->
                    ai.antigem.ui.designsystem.DsHairlineDivider()
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("使用已有记忆", style = AntiGemDesign.typography.rowTitle)
                            Text(
                                when (state.useMemories) { true -> "开启"; false -> "关闭"; null -> "原生默认" },
                                style = AntiGemDesign.typography.rowSubtitle,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        ai.antigem.ui.designsystem.DsSwitch(
                            checked = state.useMemories == true,
                            enabled = !loading,
                            onCheckedChange = { pendingSetting = false to it }
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("新会话生成记忆", style = AntiGemDesign.typography.rowTitle)
                            Text(
                                when (state.generateMemories) { true -> "开启"; false -> "关闭"; null -> "原生默认" },
                                style = AntiGemDesign.typography.rowSubtitle,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        ai.antigem.ui.designsystem.DsSwitch(
                            checked = state.generateMemories == true,
                            enabled = !loading,
                            onCheckedChange = { pendingSetting = true to it }
                        )
                    }
                    Text(
                        "配置为用户级设置；当前已加载会话的行为仍由 Codex 决定。",
                        style = AntiGemDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                settingsNotice?.let { DsHintBanner(text = it, tone = DsStatusTone.NEUTRAL) }

                ai.antigem.ui.designsystem.DsHairlineDivider()

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("原生记忆状态", style = AntiGemDesign.typography.rowTitle)
                        Text(
                            status?.let {
                                "已归纳 ${it.consolidatedThreads} 个会话 · ${if (it.ready) "V2 已就绪" else "V2 未就绪"}"
                            } ?: "查询归纳会话数与 V2 就绪状态",
                            style = AntiGemDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    DsButton(
                        text = "查询",
                        kind = DsButtonKind.OUTLINE,
                        minHeight = 36.dp,
                        enabled = !loading,
                        onClick = {
                            loading = true
                            status = null
                            statusError = null
                            scope.launch {
                                try {
                                    backend.nativeMemoryStatus().onSuccess { status = it }
                                        .onFailure { statusError = it.message ?: "原生记忆状态不可用。" }
                                } finally { loading = false }
                            }
                        }
                    )
                }
                statusError?.let { DsHintBanner(text = it, tone = DsStatusTone.NEUTRAL) }

                ai.antigem.ui.designsystem.DsHairlineDivider()

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("当前会话记忆摘要", style = AntiGemDesign.typography.rowTitle)
                        Text(
                            "仅查询已连接会话；不会自动创建或恢复会话。",
                            style = AntiGemDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    DsButton(
                        text = "读取",
                        kind = DsButtonKind.OUTLINE,
                        minHeight = 36.dp,
                        enabled = !loading,
                        onClick = {
                            loading = true
                            summary = null
                            summaryError = null
                            scope.launch {
                                try {
                                    backend.nativeMemorySummary().onSuccess { summary = it }
                                        .onFailure { summaryError = it.message ?: "原生记忆摘要不可用。" }
                                } finally { loading = false }
                            }
                        }
                    )
                }
                summaryError?.let { DsHintBanner(text = it, tone = DsStatusTone.NEUTRAL) }
                summary?.let {
                    Text("会话：${it.threadId}", style = AntiGemDesign.typography.rowSubtitle)
                    SelectionContainer {
                        Text(it.summary ?: "未返回摘要：可能已关闭记忆，或摘要尚未生成。")
                    }
                    if (!it.summary.isNullOrBlank()) {
                        DsButton(
                            text = "提取公共记忆片段",
                            kind = DsButtonKind.OUTLINE,
                            minHeight = 36.dp,
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !loading,
                            onClick = {
                                shareSource = it
                                excerpt = ""
                                shareNotice = null
                            }
                        )
                    }
                }
                shareNotice?.let { DsHintBanner(text = it, tone = DsStatusTone.NEUTRAL) }
            }
        }
    }
    pendingSetting?.let { (generate, enabled) ->
        DsConfirmDialog(title = "修改 Codex 原生记忆设置",
            message = "将${if (generate) "新会话记忆生成" else "记忆使用"}设为${if (enabled) "开启" else "关闭"}。仅修改这一个原生配置项，不清除已有记忆。",
            confirmLabel = "确认", dismissLabel = "取消", confirmEnabled = !loading,
            onDismiss = { pendingSetting = null },
            onConfirm = {
                val before = settings
                pendingSetting = null
                if (before != null) {
                    loading = true
                    settingsNotice = null
                    scope.launch {
                        try {
                            backend.setNativeMemorySetting(before, generate, enabled).onSuccess {
                                settings = it.settings
                                settingsNotice = if (it.overridden) "配置已保存，但有效设置受到覆盖。" else "已保存并核对原生设置。"
                            }.onFailure { settings = null; settingsNotice = it.message ?: "设置失败，请重新读取。" }
                        } finally { loading = false }
                    }
                }
            })
    }
    shareSource?.let { original ->
        val sourceText = original.summary.orEmpty()
        val origin = remember(original) { ai.antigem.data.memory.NativeMemoryOrigin.capture(
            "codex", "summary", original.threadId, sourceText, "") }
        val review = ai.antigem.ui.settings.rememberNativeMemoryReview(origin, null, sourceText, original.storageScope)
        val valid = excerpt.trim().let { it.isNotBlank() && it.toByteArray(Charsets.UTF_8).size <= 32 * 1024 &&
            original.summary?.contains(it) == true }
        DsConfirmDialog(title = "提取 Codex 原生记忆",
            message = "原生摘要可能包含其他项目的信息。仅保存你审核的原文片段为全局被动公共记忆，不自动分配或发送；共享记忆不按 Codex 账户隔离。",
            confirmLabel = "保存片段", dismissLabel = "取消", confirmEnabled = valid && review.ready && !loading,
            onDismiss = { shareSource = null },
            onConfirm = {
                val text = excerpt
                shareSource = null
                excerpt = ""
                loading = true
                scope.launch {
                    try {
                        backend.shareNativeMemoryExcerpt(original, text).onSuccess {
                            shareNotice = if (it) "已保存至公共记忆" else "已有相同内容或已编辑的原生副本，保留现有记忆"
                        }.onFailure { shareNotice = it.message ?: "无法提取原生记忆。" }
                    } finally { loading = false }
                }
            },
            content = {
                ai.antigem.ui.settings.NativeMemoryReviewContent(review)
                ai.antigem.ui.designsystem.DsTextField(value = excerpt, onValueChange = { excerpt = it },
                    singleLine = false, minLines = 4, maxLines = 12, label = "粘贴已审核的原文片段",
                        placeholder = "粘贴已审核的记忆原文片段…",
                        colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor()))
                if (excerpt.isNotBlank() && !valid) Text("必须是原摘要中的连续原文，最多 32 KiB。")
            })
    }
}
