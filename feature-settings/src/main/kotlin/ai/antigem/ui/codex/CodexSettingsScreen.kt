package ai.antigem.ui.codex
import ai.antigem.ui.settings.SettingsPageBody

import ai.antigem.ui.settings.AgentSettingsStatusHeader
import androidx.compose.foundation.layout.navigationBarsPadding
import ai.antigem.ui.components.openAgentSignInBrowser
import ai.antigem.ui.cloud.OnAppResume
import ai.antigem.ui.settings.AutoOpenAgentSignIn

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.ui.settings.AgentSettingAction
import ai.antigem.ui.settings.AgentCliPath
import ai.antigem.ui.settings.SettingsDesign
import ai.antigem.ui.settings.AgentCatalogText
import ai.antigem.ui.designsystem.DsConfirmDialog
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Logout
import ai.antigem.theme.AgclioDesign

import ai.antigem.ui.agents.agentStatusColor
import ai.antigem.ui.agents.codexStatusLabelRes
import ai.antigem.theme.AppColors
import ai.antigem.ui.designsystem.SettingsRowItem
import ai.antigem.ui.designsystem.SettingsRowList



import ai.antigem.core.resources.R
import ai.antigem.ui.settings.SettingsContentCard
import androidx.compose.ui.res.pluralStringResource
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
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsEmptyStateKind
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsMetricBar
import ai.antigem.ui.designsystem.DsStatusTone
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ai.antigem.ui.designsystem.rememberRouteMotionSettled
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
import ai.antigem.data.agent.codex.CodexSessionFacade
import ai.antigem.data.agent.codex.CodexLimitWindow
import ai.antigem.data.agent.codex.CodexPreferences
import ai.antigem.data.agent.codex.CodexState
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.local.LocalServerStatus
import ai.antigem.data.local.RustCodexRuntime
import ai.antigem.domain.model.AgentKind
import kotlinx.coroutines.launch
import ai.antigem.ui.settings.SettingsSection
import ai.antigem.ui.designsystem.DsActionPair

/** The pages of Settings → Codex (each opens from the Codex row list). */
enum class CodexSettingsPage(val titleRes: Int, val subtitleRes: Int) {
    ACCOUNT(R.string.claude_settings_screen_account, R.string.agent_settings_sign_in_with_chatgpt_or_sign_out),
    USAGE(R.string.codex_settings_screen_usage_limits, R.string.agent_settings_how_much_of_your_plan_s_limits_is_used_and_when_they_reset),
    PERMISSIONS(R.string.app_permissions_dialog_permissions, R.string.agent_settings_what_codex_asks_before_acting_in_new_chats),
    MCP(R.string.agent_settings_mcp_servers, R.string.agent_settings_tools_codex_can_call_presets_and_your_own_servers),
    PLUGINS(R.string.agclio_codex_native_plugins_title, R.string.agent_settings_install_plugins_from_codex_catalog_or_any_github_marketplace),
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
fun CodexSettingsGroup(backend: CodexSessionFacade, cardBg: Color, header: (@Composable () -> Unit)? = null, onOpen: (CodexSettingsPage) -> Unit) {
    val state by backend.state.collectAsStateWithLifecycle()
    val status by backend.status.collectAsStateWithLifecycle()
    val account by backend.account.collectAsStateWithLifecycle()
    val limits by backend.rateLimits.collectAsStateWithLifecycle()
    var mcp by remember { mutableStateOf<Int?>(null) }
    val routeSettled by rememberRouteMotionSettled()
    LaunchedEffect(routeSettled) {
        if (!routeSettled) return@LaunchedEffect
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
        horizontalPadding = AgclioDesign.spacing.screenHorizontal,
        groupSpacing = AgclioDesign.spacing.xl,
        header = {
            Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)) {
                header?.invoke()
                CodexSettingsStatusCard(account, limits, status, state, cardBg)
            }
        },
        groupLabels = listOf(
            stringResource(R.string.settings_group_account_service),
            stringResource(R.string.agclio_codex_settings_permissions_extensions)
        ),
        groups = listOf(
            listOf(
                row(CodexSettingsPage.ACCOUNT, DsRoundedIcons.Account,
                    if (state == CodexState.READY && account != null) account?.plan?.replaceFirstChar { it.uppercase() } ?: stringResource(R.string.agent_secondary_signed_in) else stringResource(codexStatusLabelRes(state)),
                    agentStatusColor(state)),
                row(CodexSettingsPage.USAGE, DsRoundedIcons.Usage, limits?.primary?.let { stringResource(R.string.codex_settings_screen_used, it.usedPercent.toInt().toString()) }),
                row(CodexSettingsPage.SERVER, DsRoundedIcons.Server,
                    if (state == CodexState.NOT_INSTALLED) stringResource(codexStatusLabelRes(state)) else status?.version ?: stringResource(codexStatusLabelRes(state)),
                    agentStatusColor(state))
            ),
            listOf(
                row(CodexSettingsPage.PERMISSIONS, DsRoundedIcons.Security),
                row(CodexSettingsPage.MCP, DsRoundedIcons.Mcp, mcp?.takeIf { it > 0 }?.let { pluralStringResource(R.plurals.agclio_codex_settings_mcp_count, it, it) }),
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
    backend: CodexSessionFacade,
    page: CodexSettingsPage = CodexSettingsPage.ACCOUNT,
    mcpThreadId: String? = null,
    pluginEntry: CodexPluginEntry? = null,
) {
    if (page == CodexSettingsPage.REMOTE_CONTROL) {
        CodexRemoteControlPage(backend)
        return
    }
    if (page == CodexSettingsPage.MCP) {
        CodexMcpPage(backend, mcpThreadId)
        return
    }
    if (page == CodexSettingsPage.PLUGINS) {
        CodexPluginsPage(backend, pluginEntry)
        return
    }
    if (page == CodexSettingsPage.RULES) {
        CodexRulesPage(backend)
        return
    }
    if (page == CodexSettingsPage.MEMORY) {
        val target = codexSettingsTarget(backend)
        val conversation by backend.currentConversation.collectAsStateWithLifecycle()
        val account by backend.account.collectAsStateWithLifecycle()
        val focusedAccount by backend.focusedNativeAccount.collectAsStateWithLifecycle()
        val threadAccount = focusedAccount?.takeIf { it.first == conversation?.id }?.second?.account
        androidx.compose.runtime.key(backend, target, conversation?.id, account, threadAccount) {
            CodexNativeMemoryPage(backend)
        }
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
        SettingsPageBody {
            var inventoryRevision by remember { mutableStateOf(0) }
            val target = codexSettingsTarget(backend)
            val project by ai.antigem.data.daemon.IdeDaemonManager.activeProject.collectAsStateWithLifecycle()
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
    val state by backend.state.collectAsStateWithLifecycle()
    val status by backend.status.collectAsStateWithLifecycle()
    val account by backend.account.collectAsStateWithLifecycle()
    val limits by backend.rateLimits.collectAsStateWithLifecycle()
    val login by backend.login.collectAsStateWithLifecycle()
    val startingLogin by backend.startingLoginState.collectAsStateWithLifecycle()
    val observedJob by backend.cliJob.collectAsStateWithLifecycle()
    val job = observedJob?.takeIf { ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint() }
    var loading by remember { mutableStateOf(false) }
    val remote = ai.antigem.data.preferences.AuthPreferences.currentRemoteMode
    val runtime by remember(context) { ai.antigem.data.local.RuntimeEnvironments.observeCurrent(context) }
        .collectAsStateWithLifecycle(initialValue = ai.antigem.data.local.RuntimeEnvironments.current(context))
    val selectedJob by remember(runtime.id) { ai.antigem.data.local.LocalCliJobs.observeJob(runtime.id, "codex") }.collectAsStateWithLifecycle(initialValue = null)
    val nativeJobsAvailable = ai.antigem.data.local.LocalCliJobs.available(androidx.compose.ui.platform.LocalContext.current)
    val nativeJob = selectedJob?.takeIf { it.runtimeId == runtime.id && nativeJobsAvailable }
    val jobRunning = nativeJob?.running ?: (job?.running == true)
    // Local independent Linux shares loopback 127.0.0.1 with Android; default to browser OAuth (keep Device Code as alternate).
    var alternateLogin by remember(runtime.identity, remote) { mutableStateOf(false) }
    var loginFeedback by remember(runtime.identity, remote) { mutableStateOf<String?>(null) }
    LaunchedEffect(backend) {
        backend.toasts.collect { msg ->
            if (msg.isNotBlank()) loginFeedback = msg
        }
    }

    val managedLocal = RustCodexRuntime.managesLocal(context)
    val hostStatus by LocalServerManager.rustHostStatus.collectAsStateWithLifecycle()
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

    if (page == CodexSettingsPage.ACCOUNT) {
        OnAppResume { if (!loading) scope.launch { reload() } }
    }
    AutoOpenAgentSignIn(login?.loginId, login?.url, enabled = page == CodexSettingsPage.ACCOUNT)

    SettingsPageBody {
        // ---- account
        if (page == CodexSettingsPage.ACCOUNT) SettingsContentCard {
            val accountEmail = account?.email?.takeIf { it.isNotBlank() }
            val accountPlan = account?.plan?.takeIf { it.isNotBlank() }?.replaceFirstChar { it.uppercase() }
            val isCodexSignedIn = state == CodexState.READY && account != null
            var codexAvatarUrl by remember { mutableStateOf<String?>(null) }
            LaunchedEffect(isCodexSignedIn, accountEmail, remote) {
                codexAvatarUrl = if (isCodexSignedIn && !remote) {
                    ai.antigem.data.local.AgentAccountVault.extractAvatarUrlFromCredentials(
                        context,
                        ai.antigem.data.local.AgentAccountVault.VaultProvider.CODEX,
                    )
                } else null
            }
            AgentSettingsStatusHeader(
                agent = ai.antigem.domain.model.AgentKind.CODEX,
                title = accountEmail ?: "Codex",
                status = if (isCodexSignedIn) {
                    accountPlan ?: stringResource(R.string.agent_secondary_signed_in)
                } else stringResource(codexStatusLabelRes(state)),
                statusColor = agentStatusColor(state),
                showAvatar = isCodexSignedIn,
                avatarUrl = codexAvatarUrl,
                avatarEmail = accountEmail.orEmpty(),
                avatarName = accountEmail ?: "Codex",
            )
            val l = login
            when {
                l != null -> {
                    Spacer(Modifier.height(10.dp))
                    val loginCode = l.code
                    if (loginCode != null) {
                        Text(stringResource(R.string.codex_settings_screen_open_the_link_sign_in_with_your), style = AgclioDesign.typography.rowSubtitle)
                        SelectionContainer {
                            Text(loginCode, fontSize = 26.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.padding(vertical = 8.dp))
                        }
                    } else {
                        Text(stringResource(R.string.codex_settings_screen_finish_signing_in_in_your_browser_codex), style = AgclioDesign.typography.rowSubtitle)
                    }
                    DsActionPair(
                        secondaryLabel = stringResource(R.string.accounts_ui_cancel),
                        primaryLabel = stringResource(R.string.codex_settings_screen_open_sign_in_page),
                        onSecondary = { backend.cancelLogin() },
                        onPrimary = { openAgentSignInBrowser(context, l.url) },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(l.url, style = AgclioDesign.typography.codeInline, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                state == CodexState.CHECKING -> {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        stringResource(R.string.agclio_acp_dialog_checking),
                        style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                state == CodexState.SIGNED_OUT || state == CodexState.INACTIVE -> {
                    Spacer(Modifier.height(8.dp))
                    loginFeedback?.let { msg ->
                        ai.antigem.ui.settings.CliIssueSummary(stringResource(R.string.claude_settings_screen_sign_in), msg)
                        Spacer(Modifier.height(6.dp))
                    }
                    Text(
                        stringResource(R.string.codex_settings_screen_sign_in_with_the_chatgpt_account_whose),
                        style = AgclioDesign.typography.rowSubtitle
                    )
                    Spacer(Modifier.height(10.dp))
                    val useDeviceCode = remote || alternateLogin
                    DsButton(
                        text = stringResource(R.string.claude_settings_screen_sign_in),
                        onClick = {
                            loginFeedback = null
                            backend.startLogin(deviceCode = useDeviceCode)
                        },
                        enabled = !startingLogin,
                        loading = startingLogin,
                        kind = DsButtonKind.PRIMARY
                    )
                    Text(
                        if (useDeviceCode) stringResource(R.string.codex_settings_screen_use_a_code)
                        else stringResource(R.string.codex_settings_screen_sign_in_with_chatgpt),
                        style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 6.dp)
                    )
                    if (!remote) DsButton(
                        text = stringResource(if (useDeviceCode) R.string.codex_settings_screen_sign_in_with_chatgpt
                            else R.string.codex_settings_screen_use_a_code),
                        onClick = { alternateLogin = !alternateLogin },
                        enabled = !startingLogin,
                        kind = DsButtonKind.TEXT
                    )
                }
                state == CodexState.READY && account != null -> Unit
                state == CodexState.NOT_INSTALLED -> {
                    Spacer(Modifier.height(10.dp))
                    DsButton(
                        text = stringResource(R.string.codex_settings_screen_install_codex),
                        kind = DsButtonKind.PRIMARY,
                        leadingIcon = DsRoundedIcons.Download,
                        enabled = !jobRunning,
                        loading = jobRunning,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { backend.startCliJob("install") }
                    )
                }
                state != CodexState.READY -> {
                    Spacer(Modifier.height(8.dp))
                    val failure = (hostStatus as? LocalServerStatus.Error)?.message.takeIf { managedLocal }
                        ?: status?.error
                        ?: loginFeedback
                    failure?.let { ai.antigem.ui.settings.CliIssueSummary(stringResource(R.string.cli_panel_connect), it) }
                    if (managedLocal && hostStatus is LocalServerStatus.Error) {
                        DsButton(
                            text = stringResource(R.string.servers_settings_screen_start),
                            kind = DsButtonKind.PRIMARY,
                            enabled = !loading && !waitingForHost,
                            onClick = {
                                waitingForHost = true
                                LocalServerManager.startRustHost(context)
                            }
                        )
                    } else {
                        DsButton(
                            text = stringResource(R.string.agclio_acp_dialog_refresh),
                            kind = DsButtonKind.SECONDARY,
                            enabled = !loading,
                            loading = loading,
                            onClick = { scope.launch { reload() } }
                        )
                    }
                }
            }
            ai.antigem.ui.settings.AgentCliJobFeedback(job?.kind, jobRunning, job?.exit_code, job?.log.orEmpty(), local = nativeJob)
        }
        if (page == CodexSettingsPage.ACCOUNT && !remote) {
            ai.antigem.ui.agents.SavedAccountsVaultCard(
                provider = ai.antigem.data.local.AgentAccountVault.VaultProvider.CODEX,
                isSignedIn = state == CodexState.READY && account != null,
                currentLabel = account?.email.orEmpty(),
                currentEmail = account?.email.orEmpty(),
                currentPlan = account?.plan.orEmpty(),
                refreshKey = runtime.id,
                onAfterSwitch = { scope.launch { reload() } },
            )
        }
        if (page == CodexSettingsPage.ACCOUNT && state == CodexState.READY && account != null) {
            var confirmSignOut by remember { mutableStateOf(false) }
            ai.antigem.ui.designsystem.DsDangerRow(
                label = stringResource(R.string.accounts_ui_sign_out),
                icon = DsRoundedIcons.Logout,
                onClick = { confirmSignOut = true },
            )
            if (confirmSignOut) DsConfirmDialog(
                title = stringResource(R.string.accounts_ui_sign_out),
                message = stringResource(R.string.agclio_codex_settings_sign_out_warning),
                confirmLabel = stringResource(R.string.accounts_ui_sign_out),
                dismissLabel = stringResource(R.string.accounts_ui_cancel),
                destructive = true,
                onDismiss = { confirmSignOut = false },
                onConfirm = {
                    confirmSignOut = false
                    backend.logout()
                },
            )
        }

        // ---- usage
        if (page == CodexSettingsPage.USAGE) {
            LaunchedEffect(Unit) { backend.refreshRateLimits() }
            SettingsContentCard {
                (limits?.plan ?: account?.plan)?.let {
                    Text(
                        stringResource(R.string.codex_settings_screen_plan_every_codex_model_counts_toward_the, it.replaceFirstChar { c -> c.uppercase() }),
                        style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(8.dp))
                }
                val lim = limits
                when {
                    lim == null -> Text(
                        if (state == CodexState.READY) stringResource(R.string.codex_settings_screen_no_usage_information_yet) else stringResource(R.string.codex_settings_screen_sign_in_to_codex_to_see_your),
                        style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    lim.primary == null && lim.secondary == null -> Text(stringResource(R.string.codex_settings_screen_no_limits_reported_for_this_account), style = AgclioDesign.typography.rowSubtitle)
                    else -> {
                        lim.primary?.let { LimitRow(it) }
                        lim.secondary?.let { Spacer(Modifier.height(10.dp)); LimitRow(it) }
                    }
                }
            }
        }

        // ---- approvals for new chats
        if (page == CodexSettingsPage.PERMISSIONS) {
            if (managedLocal) {
                val codexSandboxEnabled by remember(context) {
                    ai.antigem.data.local.LocalCliSandboxPrefs.observeEnabled(
                        context,
                        ai.antigem.data.local.LocalCliSandboxAgent.CODEX
                    )
                }.collectAsStateWithLifecycle()
                ai.antigem.ui.designsystem.DsSettingsGroup(1) {
                    ai.antigem.ui.designsystem.DsSettingsRow(
                        title = stringResource(R.string.agclio_codex_settings_terminal_sandbox),
                        subtitle = stringResource(R.string.agclio_codex_settings_sandbox_applies),
                        onClick = {
                            ai.antigem.data.local.LocalCliSandboxPrefs.setEnabled(
                                context,
                                ai.antigem.data.local.LocalCliSandboxAgent.CODEX,
                                !codexSandboxEnabled
                            )
                        },
                        trailing = {
                            ai.antigem.ui.designsystem.DsSwitch(
                                checked = codexSandboxEnabled,
                                onCheckedChange = { enabled ->
                                    ai.antigem.data.local.LocalCliSandboxPrefs.setEnabled(
                                        context,
                                        ai.antigem.data.local.LocalCliSandboxAgent.CODEX,
                                        enabled
                                    )
                                }
                            )
                        }
                    )
                }
            }
            CodexPermissionProfilesPanel(backend)
            if (managedLocal) ai.antigem.ui.settings.SettingsSectionFooter(stringResource(R.string.agclio_codex_settings_sandbox_compatibility))
        }

        // ---- server
        if (page == CodexSettingsPage.SERVER) {
            SettingsContentCard {
                // 版本优先取原生状态，缺失时回退到受管安装记录的版本，避免头部只剩「运行中」。
                val headerVersion = status?.version
                    ?: if (nativeJobsAvailable) {
                        ai.antigem.ui.settings
                            .managedCliVersion("codex", runtime.id, nativeJob?.inventoryRevision ?: 0L)
                            ?.takeUnless { it == "已安装" }
                    } else null
                AgentSettingsStatusHeader(
                    agent = ai.antigem.domain.model.AgentKind.CODEX,
                    title = "Codex",
                    status = listOfNotNull(
                        if (status?.running == true) stringResource(R.string.agent_secondary_running) else stringResource(codexStatusLabelRes(state)),
                        headerVersion
                    ).joinToString(" · "),
                    statusColor = agentStatusColor(state)
                )
            }
            SettingsSection(
                title = stringResource(R.string.agent_secondary_service_actions),
                footer = if (state == CodexState.NOT_INSTALLED) {
                    if (status?.termux_package == true) stringResource(R.string.codex_settings_screen_codex_is_not_installed_on_this_phone)
                    else stringResource(R.string.codex_settings_screen_codex_is_not_installed_on_the_server)
                } else null
            ) {
                val managedVersion = if (nativeJobsAvailable) ai.antigem.ui.settings.managedCliVersion("codex", runtime.id,
                    nativeJob?.inventoryRevision ?: 0L) else null
                val installed = status?.installed == true || managedVersion != null
                val showCodexActions = nativeJobsAvailable || status?.installed == true || (!installed && state == CodexState.NOT_INSTALLED)
                val hasJobFeedback = nativeJob != null || job != null
                if (showCodexActions || hasJobFeedback) {
                    ai.antigem.ui.designsystem.DsGroupedCard {
                        if (showCodexActions) {
                            if (!installed) {
                                ai.antigem.ui.designsystem.DsSettingsRow(
                                    title = stringResource(R.string.codex_settings_screen_install_codex),
                                    icon = DsRoundedIcons.Download,
                                    showChevron = true,
                                    enabled = !jobRunning,
                                    onClick = { backend.startCliJob("install") },
                                )
                            } else {
                                ai.antigem.ui.settings.AgentCliUpdateAction(
                                    "codex", runtime, managedVersion?.takeUnless { it == "已安装" } ?: status?.version,
                                    enabled = !jobRunning,
                                    busy = jobRunning,
                                    revision = nativeJob?.inventoryRevision ?: job?.exit_code,
                                    local = nativeJob,
                                ) {
                                    backend.startCliJob("update")
                                }
                            }
                        }
                        if (hasJobFeedback) {
                            ai.antigem.ui.settings.AgentCliJobFeedback(
                                job?.kind, jobRunning, job?.exit_code, job?.log.orEmpty(),
                                local = nativeJob,
                                inlineProgressHandled = showCodexActions && installed,
                                applyHorizontalPadding = true,
                            )
                        }
                    }
                }
                status?.error?.takeIf { state != CodexState.READY }?.let {
                    ai.antigem.ui.settings.CliIssueSummary(stringResource(R.string.cli_panel_connect), it)
                }
            }
            AgentCliPath(status?.binary, popup = true)
            if (managedLocal) {
                var sharedRequested by remember { mutableStateOf(RustCodexRuntime.sharedTuiRequested(context)) }
                var confirmShared by remember { mutableStateOf(false) }
                ai.antigem.ui.designsystem.DsSettingsGroup(1) {
                    ai.antigem.ui.designsystem.DsSettingsRow(
                        title = stringResource(R.string.agent_secondary_shared_server),
                        subtitle = stringResource(R.string.agent_secondary_shared_server_detail),
                        trailing = {
                            ai.antigem.ui.designsystem.DsSwitch(
                                checked = sharedRequested,
                                enabled = !jobRunning,
                                onCheckedChange = { confirmShared = true }
                            )
                        }
                    )
                }
                if (confirmShared) DsConfirmDialog(
                    title = stringResource(if (sharedRequested) R.string.agent_secondary_shared_off else R.string.agent_secondary_shared_on),
                    message = stringResource(R.string.agent_secondary_shared_confirm),
                    confirmLabel = stringResource(R.string.claude_providers_page_save),
                    dismissLabel = stringResource(R.string.accounts_ui_cancel),
                    onDismiss = { confirmShared = false },
                    onConfirm = {
                        confirmShared = false
                        val next = !sharedRequested
                        RustCodexRuntime.setSharedTuiRequested(context, next)
                        sharedRequested = next
                    }
                )
            }
            CodexNativeQuickActions(
                runtime = runtime,
                enabled = !remote && !jobRunning && status?.installed == true,
            )
        }
    }
}

@Composable
private fun LimitRow(w: CodexLimitWindow) {
    val used = (w.usedPercent / 100.0).coerceIn(0.0, 1.0).toFloat()
    val window = w.windowMinutes?.let { minutes ->
        stringResource(R.string.agclio_codex_settings_quota_window, codexSettingsMinutesLabel(minutes))
    } ?: stringResource(R.string.agclio_native_chat_quota_default)
    val resets = w.resetsAt?.let { seconds ->
        val left = seconds * 1000 - System.currentTimeMillis()
        if (left <= 0) stringResource(R.string.agclio_codex_settings_just_reset)
        else stringResource(R.string.agclio_codex_settings_reset_in, codexSettingsMinutesLabel(left / 60_000, hoursOnlyUntil48 = true))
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
    resets?.let { Text(it, style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 3.dp)) }
}

@Composable
private fun codexSettingsMinutesLabel(minutes: Long, hoursOnlyUntil48: Boolean = false): String = when {
    minutes >= 60 * 24 * (if (hoursOnlyUntil48) 2 else 1) -> (minutes / (60 * 24)).let {
        pluralStringResource(R.plurals.agclio_native_chat_quota_days, it.toInt(), it)
    }
    minutes >= 60 -> (minutes / 60).let {
        pluralStringResource(R.plurals.agclio_native_chat_quota_hours, it.toInt(), it)
    }
    else -> pluralStringResource(R.plurals.agclio_native_chat_quota_minutes, minutes.toInt(), minutes)
}

@Composable
private fun codexSettingsTarget(backend: CodexSessionFacade): String {
    val context = LocalContext.current
    val runtime by remember(context) { ai.antigem.data.local.RuntimeEnvironments.observeCurrent(context) }
        .collectAsStateWithLifecycle(initialValue = ai.antigem.data.local.RuntimeEnvironments.current(context))
    val auth = remember(context) { ai.antigem.data.preferences.AuthPreferences.getInstance(context) }
    val remote by remember(auth) { auth.observeRemoteMode() }.collectAsStateWithLifecycle(initialValue = ai.antigem.data.preferences.AuthPreferences.currentRemoteMode)
    val endpoint by auth.agyBridgeHttpUrl.collectAsStateWithLifecycle(initialValue = ai.antigem.data.preferences.AuthPreferences.currentBridgeHttpUrl)
    return remember(runtime.id, remote, endpoint) { backend.mcpSettingsTarget() }
}

/** Official effective inventory; the shared panel handles file import/update/remove. */
@Composable
private fun CodexNativeSkillsPanel(backend: CodexSessionFacade, inventoryRevision: Int, settingsTarget: String) {
    val catalogText = AgentCatalogText.current()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var skills by remember { mutableStateOf<List<CodexSessionFacade.NativeSkill>>(emptyList()) }
    var busy by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    suspend fun reload() {
        busy = true
        error = null
        try {
            backend.nativeSkills(settingsTarget = settingsTarget).onSuccess { skills = it }.onFailure {
                skills = emptyList()
                error = it.message ?: context.getString(R.string.agclio_codex_settings_skills_read_failed)
            }
        } finally { busy = false }
    }
    LaunchedEffect(backend, inventoryRevision) { reload() }
    SettingsContentCard {
        Text(stringResource(R.string.agclio_codex_settings_native_skills), style = AgclioDesign.typography.rowTitle)
        if (busy && skills.isEmpty() && error == null) {
            DsLoadingRow(stringResource(R.string.project_checkpoints_screen_loading))
        }
        error?.let { ai.antigem.ui.settings.CliIssueSummary(stringResource(R.string.cli_panel_skills), it) }
        if (!busy && error == null && skills.isEmpty()) {
            DsEmptyState(
                icon = DsRoundedIcons.Skills,
                title = stringResource(R.string.agclio_codex_settings_skills_none),
                kind = DsEmptyStateKind.INLINE
            )
        }
        skills.forEach { skill ->
            Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(skill.name, style = AgclioDesign.typography.rowTitle)
                    Text(listOfNotNull(skill.scope?.let(catalogText::name), skill.path).joinToString(" · "),
                        style = AgclioDesign.typography.rowSubtitle, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (skill.description.isNotBlank()) Text(skill.description,
                        style = AgclioDesign.typography.rowSubtitle, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                Spacer(Modifier.width(8.dp))
                val enabled = skill.enabled
                DsButton(text = stringResource(when (enabled) { true -> R.string.agclio_codex_settings_disable; false -> R.string.agclio_codex_settings_enable; null -> R.string.agclio_codex_settings_unknown }),
                    kind = DsButtonKind.SECONDARY, enabled = !busy && enabled != null,
                    onClick = {
                        if (!busy && enabled != null) {
                            busy = true
                            scope.launch {
                                try {
                                    backend.setNativeSkillEnabled(skill.path, !enabled, settingsTarget)
                                        .onSuccess { reload() }
                                        .onFailure { error = it.message ?: context.getString(R.string.agclio_codex_settings_skills_write_failed) }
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
private fun CodexNativeMemoryPage(backend: CodexSessionFacade) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var initialReadPending by remember { mutableStateOf(true) }
    var loading by remember { mutableStateOf(false) }
    var settings by remember { mutableStateOf<CodexSessionFacade.NativeMemorySettings?>(null) }
    var settingsNotice by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf<CodexSessionFacade.NativeMemoryStatus?>(null) }
    var statusError by remember { mutableStateOf<String?>(null) }
    var summary by remember { mutableStateOf<CodexSessionFacade.NativeMemorySummary?>(null) }
    var summaryError by remember { mutableStateOf<String?>(null) }
    var pendingSetting by remember { mutableStateOf<Pair<Boolean, Boolean>?>(null) }
    var shareSource by remember { mutableStateOf<CodexSessionFacade.NativeMemorySummary?>(null) }
    var excerpt by remember { mutableStateOf("") }
    var shareNotice by remember { mutableStateOf<String?>(null) }

    fun refreshAll() {
        if (loading) return
        loading = true
        settingsNotice = null
        statusError = null
        summaryError = null
        scope.launch {
            try {
                backend.nativeMemorySettings()
                    .onSuccess { settings = it }
                    .onFailure { settingsNotice = it.message ?: context.getString(R.string.agclio_codex_settings_memory_read_failed) }
                backend.nativeMemoryStatus()
                    .onSuccess { status = it }
                    .onFailure { statusError = it.message ?: context.getString(R.string.agclio_codex_settings_memory_read_failed) }
                backend.nativeMemorySummary()
                    .onSuccess { summary = it }
                    .onFailure { summaryError = it.message ?: context.getString(R.string.agclio_codex_settings_memory_read_failed) }
            } finally {
                initialReadPending = false
                loading = false
            }
        }
    }

    LaunchedEffect(Unit) { refreshAll() }

    SettingsPageBody {
        ai.antigem.ui.settings.SettingsSection(title = stringResource(R.string.agclio_codex_settings_memory_controls)) {
            if (initialReadPending && settings == null) {
                SettingsContentCard {
                    DsLoadingRow(stringResource(R.string.agclio_codex_settings_memory_loading))
                }
            }
            settings?.let { state ->
                val featureStatus = when (state.featureEnabled) {
                    true -> stringResource(R.string.agclio_codex_settings_enabled)
                    false -> stringResource(R.string.agclio_codex_settings_disabled)
                    null -> stringResource(R.string.agclio_codex_settings_cli_default)
                }
                ai.antigem.ui.designsystem.DsSettingsGroup(3) { index ->
                    when (index) {
                        0 -> ai.antigem.ui.designsystem.DsSettingsRow(
                            title = stringResource(R.string.agclio_codex_settings_native_memory),
                            trailingText = featureStatus
                        )
                        1 -> ai.antigem.ui.designsystem.DsSettingsRow(
                            title = stringResource(R.string.agclio_codex_settings_memory_use),
                            subtitle = if (state.useMemories == null) stringResource(R.string.agclio_codex_settings_cli_default) else null,
                            enabled = !loading,
                            onClick = { pendingSetting = false to (state.useMemories != true) },
                            trailing = {
                                ai.antigem.ui.designsystem.DsSwitch(
                                    checked = state.useMemories == true,
                                    enabled = !loading,
                                    onCheckedChange = { pendingSetting = false to it }
                                )
                            }
                        )
                        else -> ai.antigem.ui.designsystem.DsSettingsRow(
                            title = stringResource(R.string.agclio_codex_settings_memory_generate),
                            subtitle = if (state.generateMemories == null) stringResource(R.string.agclio_codex_settings_cli_default) else null,
                            enabled = !loading,
                            onClick = { pendingSetting = true to (state.generateMemories != true) },
                            trailing = {
                                ai.antigem.ui.designsystem.DsSwitch(
                                    checked = state.generateMemories == true,
                                    enabled = !loading,
                                    onCheckedChange = { pendingSetting = true to it }
                                )
                            }
                        )
                    }
                }
            }
            settingsNotice?.let { DsHintBanner(text = it, tone = DsStatusTone.NEUTRAL) }
        }

        ai.antigem.ui.settings.SettingsSection(title = stringResource(R.string.agclio_codex_settings_stored_memory)) {
            SettingsContentCard {
                status?.let { st ->
                    Text(
                        stringResource(
                            R.string.agclio_codex_settings_consolidated,
                            st.consolidatedThreads,
                            stringResource(if (st.ready) R.string.main_ui_ready else R.string.agclio_codex_settings_not_ready),
                        ),
                        style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                val summaryText = summary?.summary?.takeIf { it.isNotBlank() }
                when {
                    initialReadPending -> DsLoadingRow(stringResource(R.string.agclio_codex_settings_stored_loading))
                    summaryText != null -> {
                        SelectionContainer {
                            Text(summaryText, style = MaterialTheme.typography.bodyMedium)
                        }
                        DsButton(
                            text = stringResource(R.string.agclio_codex_settings_copy_shared),
                            kind = DsButtonKind.SECONDARY,
                            minHeight = 36.dp,
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !loading,
                            onClick = {
                                shareSource = summary
                                excerpt = ""
                                shareNotice = null
                            }
                        )
                    }
                    else -> {
                        Text(
                            summaryError ?: statusError ?: stringResource(R.string.agclio_codex_settings_memory_empty),
                            style = AgclioDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                statusError?.takeIf {
                    !initialReadPending && (summaryText != null || (summaryError != null && summaryError != it))
                }?.let { DsHintBanner(text = it, tone = DsStatusTone.WARNING) }
                shareNotice?.let { DsHintBanner(text = it, tone = DsStatusTone.NEUTRAL) }
            }
        }
    }
    pendingSetting?.let { (generate, enabled) ->
        DsConfirmDialog(title = stringResource(R.string.agclio_codex_settings_change_memory_title),
            message = stringResource(
                when {
                    generate && enabled -> R.string.agclio_codex_settings_generate_on
                    generate -> R.string.agclio_codex_settings_generate_off
                    enabled -> R.string.agclio_codex_settings_use_on
                    else -> R.string.agclio_codex_settings_use_off
                }
            ),
            confirmLabel = stringResource(R.string.agclio_codex_settings_confirm), dismissLabel = stringResource(R.string.accounts_ui_cancel), confirmEnabled = !loading,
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
                                settingsNotice = context.getString(if (it.overridden) R.string.agclio_codex_settings_overridden else R.string.agclio_codex_settings_saved_verified)
                            }.onFailure { settings = null; settingsNotice = it.message ?: context.getString(R.string.agclio_codex_settings_memory_save_failed) }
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
        DsConfirmDialog(title = stringResource(R.string.agclio_codex_settings_share_title),
            message = stringResource(R.string.agclio_codex_settings_share_warning),
            confirmLabel = stringResource(R.string.agclio_codex_settings_save_excerpt), dismissLabel = stringResource(R.string.accounts_ui_cancel), confirmEnabled = valid && review.ready && !loading,
            onDismiss = { shareSource = null },
            onConfirm = {
                val text = excerpt
                shareSource = null
                excerpt = ""
                loading = true
                scope.launch {
                    try {
                        backend.shareNativeMemoryExcerpt(original, text).onSuccess {
                            shareNotice = context.getString(if (it) R.string.agclio_codex_settings_shared_saved else R.string.agclio_codex_settings_shared_unchanged)
                        }.onFailure { shareNotice = it.message ?: context.getString(R.string.agclio_codex_settings_share_failed) }
                    } finally { loading = false }
                }
            },
            content = {
                ai.antigem.ui.settings.NativeMemoryReviewContent(review)
                ai.antigem.ui.designsystem.DsTextField(value = excerpt, onValueChange = { excerpt = it },
                    singleLine = false, minLines = 4, maxLines = 12, label = stringResource(R.string.agclio_codex_settings_excerpt),
                        colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor()))
                if (excerpt.isNotBlank() && !valid) Text(stringResource(R.string.agclio_codex_settings_excerpt_invalid))
            })
    }
}
