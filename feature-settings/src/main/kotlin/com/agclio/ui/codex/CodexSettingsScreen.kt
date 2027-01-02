package com.agclio.ui.codex
import com.agclio.ui.settings.SettingsPageBody

import com.agclio.ui.settings.AgentSettingsStatusHeader
import com.agclio.ui.components.openAgentSignInBrowser
import com.agclio.ui.cloud.OnAppResume
import com.agclio.ui.settings.AutoOpenAgentSignIn

import com.agclio.ui.designsystem.DsRoundedIcons

import com.agclio.ui.settings.AgentCliPath
import com.agclio.ui.designsystem.DsConfirmDialog
import com.agclio.theme.AgclioDesign

import com.agclio.ui.agents.agentStatusColor
import com.agclio.ui.agents.codexStatusLabelRes
import com.agclio.theme.AppColors
import com.agclio.ui.designsystem.SettingsRowItem
import com.agclio.ui.designsystem.SettingsRowList



import com.agclio.core.resources.R
import com.agclio.ui.agents.ProviderAccountHeroState
import com.agclio.ui.agents.ProviderSettingsHeroHeader
import com.agclio.ui.agents.projectCodexHero
import com.agclio.ui.settings.SettingsContentCard
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsMetricBar
import com.agclio.ui.designsystem.DsStatusTone
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.agclio.ui.designsystem.rememberRouteMotionSettled
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.agclio.data.agent.codex.CodexSessionFacade
import com.agclio.data.agent.codex.CodexLimitWindow
import com.agclio.data.agent.codex.CodexState
import com.agclio.data.local.LocalServerManager
import com.agclio.data.local.LocalServerStatus
import com.agclio.data.local.RustCodexRuntime
import com.agclio.domain.model.AgentKind
import kotlinx.coroutines.launch
import com.agclio.ui.settings.SettingsSection
import com.agclio.ui.designsystem.DsActionPair

/** The pages of Settings → Codex (each opens from the Codex row list). */
enum class CodexSettingsPage(val titleRes: Int, val subtitleRes: Int) {
    ACCOUNT(R.string.claude_settings_screen_account, R.string.agent_settings_sign_in_with_chatgpt_or_sign_out),
    USAGE(R.string.codex_settings_screen_usage_limits, R.string.agent_settings_how_much_of_your_plan_s_limits_is_used_and_when_they_reset),
    PERMISSIONS(R.string.app_permissions_dialog_permissions, R.string.agent_settings_what_codex_asks_before_acting_in_new_chats),
    MCP(R.string.settings_section_shared_mcp_title, R.string.agent_mcp_subtitle),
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
    val heroState = projectCodexHero(state, account != null)
    val routeSettled by rememberRouteMotionSettled()
    LaunchedEffect(routeSettled) {
        if (!routeSettled) return@LaunchedEffect
        if (com.agclio.data.preferences.AuthPreferences.isRemoteEndpoint()) {
            backend.refreshStatus()
        } else {
            com.agclio.data.session.RustBridgeControlStore.refreshPreflight()
        }
    }
    @Composable
    fun row(page: CodexSettingsPage, icon: androidx.compose.ui.graphics.vector.ImageVector, value: String? = null, valueColor: Color? = null) =
        SettingsRowItem(icon, AppColors.primary, stringResource(page.titleRes), value, valueColor,
            leading = if (page == CodexSettingsPage.ACCOUNT) {
                @Composable { com.agclio.ui.components.AgentBrandLogo(com.agclio.domain.model.AgentKind.CODEX, size = com.agclio.ui.components.BrandLogoSizes.Settings) }
            } else null
        ) { onOpen(page) }
    SettingsRowList(
        cardBg = cardBg,
        horizontalPadding = AgclioDesign.spacing.screenHorizontal,
        groupSpacing = AgclioDesign.spacing.xl,
        header = {
            ProviderSettingsHeroHeader(header) {
                CodexSettingsStatusCard(account, status, heroState, cardBg) {
                    onOpen(if (heroState == ProviderAccountHeroState.NOT_INSTALLED) CodexSettingsPage.SERVER else CodexSettingsPage.ACCOUNT)
                }
            }
        },
        groupLabels = listOf(
            stringResource(R.string.settings_group_account_service),
            stringResource(R.string.agclio_codex_settings_permissions_extensions)
        ),
        groups = listOf(
            listOf(
                row(CodexSettingsPage.ACCOUNT, DsRoundedIcons.Account,
                    stringResource(heroState.labelRes),
                    com.agclio.ui.designsystem.dsStatusContentColor(heroState.tone)),
                row(CodexSettingsPage.USAGE, DsRoundedIcons.Usage, limits?.primary?.let { stringResource(R.string.codex_settings_screen_used, it.usedPercent.toInt().toString()) }),
                row(CodexSettingsPage.SERVER, DsRoundedIcons.Server,
                    listOfNotNull(status?.version?.takeIf { it.isNotBlank() },
                        when {
                            status?.running == true -> stringResource(R.string.status_card_codex_running)
                            status?.installed == true && state == CodexState.INACTIVE -> stringResource(R.string.status_card_codex_stopped)
                            else -> stringResource(codexStatusLabelRes(state))
                        }).joinToString(" · "),
                    agentStatusColor(state))
            ),
            listOf(
                row(CodexSettingsPage.PERMISSIONS, DsRoundedIcons.Security),
                row(CodexSettingsPage.MCP, DsRoundedIcons.Mcp),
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
    pluginEntry: CodexPluginEntry? = null,
    sharedMcpManager: com.agclio.data.agent.extensions.SharedMcpManager? = null,
) {
    if (page == CodexSettingsPage.MCP) {
        com.agclio.ui.settings.AgentNativeMcpPage(AgentKind.CODEX, sharedMcpManager)
        return
    }
    if (page == CodexSettingsPage.REMOTE_CONTROL) {
        CodexRemoteControlPage(backend)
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
            val project by com.agclio.data.daemon.IdeDaemonManager.activeProject.collectAsStateWithLifecycle()
            val ownerEpoch = com.agclio.ui.settings.observedSettingsReadEpoch(androidx.compose.ui.platform.LocalContext.current)
            androidx.compose.runtime.key(target, project?.path, ownerEpoch) { CodexNativeSkillsPanel(backend, inventoryRevision, target) }
            com.agclio.ui.settings.AgentSkillsPanel(AgentKind.CODEX, AppColors.primary) {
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
    val job = observedJob?.takeIf { com.agclio.data.preferences.AuthPreferences.isRemoteEndpoint() }
    var loading by remember { mutableStateOf(false) }
    val remote = com.agclio.data.preferences.AuthPreferences.currentRemoteMode
    val runtime by remember(context) { com.agclio.data.local.RuntimeEnvironments.observeCurrent(context) }
        .collectAsStateWithLifecycle(initialValue = com.agclio.data.local.RuntimeEnvironments.current(context))
    val selectedJob by remember(runtime.id) { com.agclio.data.local.LocalCliJobs.observeJob(runtime.id, "codex") }.collectAsStateWithLifecycle(initialValue = null)
    val nativeJobsAvailable = com.agclio.data.local.LocalCliJobs.available(androidx.compose.ui.platform.LocalContext.current)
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
            val rustAuthCatalog by com.agclio.data.session.RustBridgeControlStore.scopedAuthCatalog.collectAsStateWithLifecycle()
            val codexAvatarUrl = remember(isCodexSignedIn, rustAuthCatalog) {
                if (isCodexSignedIn) com.agclio.data.session.RustBridgeControlStore.avatarUrlFor(com.agclio.domain.model.AgentKind.CODEX) else null
            }
            AgentSettingsStatusHeader(
                agent = com.agclio.domain.model.AgentKind.CODEX,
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
                        com.agclio.ui.settings.CliIssueSummary(stringResource(R.string.claude_settings_screen_sign_in), msg)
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
                state == CodexState.NOT_INSTALLED || status?.installed == false -> {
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
                    failure?.let {
                        com.agclio.ui.settings.CliIssueSummary(stringResource(R.string.cli_panel_connect), it)
                        Spacer(Modifier.height(8.dp))
                    }
                    val useDeviceCode = remote || alternateLogin
                    // Account actions always enter the native login transaction.
                    // A stopped bridge is not a different login mode.
                    DsActionPair(
                        secondaryLabel = stringResource(R.string.agclio_acp_dialog_refresh),
                        primaryLabel = stringResource(R.string.claude_settings_screen_sign_in),
                        onSecondary = { scope.launch { reload() } },
                        onPrimary = {
                            loginFeedback = null
                            backend.startLogin(deviceCode = useDeviceCode)
                        },
                        secondaryEnabled = !loading && !startingLogin,
                        primaryEnabled = !startingLogin && state != CodexState.DISABLED,
                        primaryLoading = startingLogin,
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (!remote) {
                        DsButton(
                            text = stringResource(
                                if (useDeviceCode) R.string.codex_settings_screen_sign_in_with_chatgpt
                                else R.string.codex_settings_screen_use_a_code
                            ),
                            onClick = { alternateLogin = !alternateLogin },
                            enabled = !startingLogin,
                            kind = DsButtonKind.TEXT
                        )
                    }
                }
            }
            com.agclio.ui.settings.AgentCliJobFeedback(job?.kind, jobRunning, job?.exit_code, job?.log.orEmpty(), local = nativeJob)
        }
        if (page == CodexSettingsPage.ACCOUNT && state == CodexState.READY && account != null) {
            var confirmSignOut by remember { mutableStateOf(false) }
            com.agclio.ui.designsystem.DsDangerRow(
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
                    com.agclio.data.local.LocalCliSandboxPrefs.observeEnabled(
                        context,
                        com.agclio.data.local.LocalCliSandboxAgent.CODEX
                    )
                }.collectAsStateWithLifecycle()
                com.agclio.ui.designsystem.DsSettingsGroup(1) {
                    com.agclio.ui.designsystem.DsSettingsRow(
                        title = stringResource(R.string.agclio_codex_settings_terminal_sandbox),
                        subtitle = stringResource(R.string.agclio_codex_settings_sandbox_applies),
                        onClick = {
                            com.agclio.data.local.LocalCliSandboxPrefs.setEnabled(
                                context,
                                com.agclio.data.local.LocalCliSandboxAgent.CODEX,
                                !codexSandboxEnabled
                            )
                        },
                        trailing = {
                            com.agclio.ui.designsystem.DsSwitch(
                                checked = codexSandboxEnabled,
                                onCheckedChange = { enabled ->
                                    com.agclio.data.local.LocalCliSandboxPrefs.setEnabled(
                                        context,
                                        com.agclio.data.local.LocalCliSandboxAgent.CODEX,
                                        enabled
                                    )
                                }
                            )
                        }
                    )
                }
            }
            CodexPermissionProfilesPanel(backend)
            if (managedLocal) com.agclio.ui.settings.SettingsSectionFooter(stringResource(R.string.agclio_codex_settings_sandbox_compatibility))
        }

        // ---- server
        if (page == CodexSettingsPage.SERVER) {
            val managedVersion = if (nativeJobsAvailable) com.agclio.ui.settings.managedCliVersion("codex", runtime) else null
            SettingsContentCard {
                // 版本优先取原生状态，缺失时回退到同一批已确认安装记录。
                val headerVersion = status?.version ?: managedVersion?.takeUnless { it == "已安装" }
                AgentSettingsStatusHeader(
                    agent = com.agclio.domain.model.AgentKind.CODEX,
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
                val canManage = (nativeJobsAvailable && runtime.isInstalled && runtime.supportsStdio) ||
                    (com.agclio.data.preferences.AuthPreferences.isRemoteEndpoint() &&
                        com.agclio.data.remote.RemoteServerManager.usesManagedRustCodexComponent(context))
                val installed = status?.installed == true || managedVersion != null
                val action = com.agclio.ui.settings.cliComponentAction(canManage, installed,
                    state == CodexState.NOT_INSTALLED, (nativeJob?.kind ?: job?.kind).takeIf { jobRunning })
                val showCodexActions = action != com.agclio.ui.settings.CliComponentAction.NONE
                val showUpdate = action == com.agclio.ui.settings.CliComponentAction.UPDATE
                val hasJobFeedback = nativeJob != null || job != null
                if (showCodexActions || hasJobFeedback || managedLocal) {
                    com.agclio.ui.designsystem.DsGroupedCard {
                        if (managedLocal) {
                            com.agclio.ui.designsystem.DsSettingsRow(
                                title = stringResource(
                                    if (hostStatus is LocalServerStatus.Running) R.string.codex_settings_screen_restart
                                    else R.string.servers_settings_screen_start
                                ),
                                icon = DsRoundedIcons.Refresh,
                                showChevron = true,
                                enabled = installed && !loading && !waitingForHost && !jobRunning,
                                onClick = {
                                    waitingForHost = true
                                    LocalServerManager.startRustHost(context, restart = true)
                                },
                            )
                            if (showCodexActions && !showUpdate) com.agclio.ui.designsystem.DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
                        }
                        if (showCodexActions) {
                            if (!showUpdate) {
                                com.agclio.ui.designsystem.DsSettingsRow(
                                    title = stringResource(R.string.codex_settings_screen_install_codex),
                                    icon = DsRoundedIcons.Download,
                                    showChevron = true,
                                    enabled = !jobRunning,
                                    onClick = { backend.startCliJob("install") },
                                )
                            } else {
                                com.agclio.ui.settings.AgentCliUpdateAction(
                                    "codex", runtime, managedVersion?.takeUnless { it == "已安装" } ?: status?.version,
                                    enabled = !jobRunning,
                                    busy = jobRunning,
                                    revision = nativeJob?.inventoryRevision ?: job?.exit_code,
                                    local = nativeJob,
                                    showLeadingDivider = managedLocal,
                                ) {
                                    backend.startCliJob("update")
                                }
                            }
                        }
                        if (hasJobFeedback) {
                            com.agclio.ui.settings.AgentCliJobFeedback(
                                job?.kind, jobRunning, job?.exit_code, job?.log.orEmpty(),
                                local = nativeJob,
                                inlineProgressHandled = showUpdate,
                                applyHorizontalPadding = true,
                            )
                        }
                    }
                }
                status?.error?.takeIf { state != CodexState.READY }?.let {
                    com.agclio.ui.settings.CliIssueSummary(stringResource(R.string.cli_panel_connect), it)
                }
            }
            AgentCliPath(status?.binary, popup = true)
            if (managedLocal) {
                var sharedRequested by remember { mutableStateOf(RustCodexRuntime.sharedTuiRequested(context)) }
                var confirmShared by remember { mutableStateOf(false) }
                com.agclio.ui.designsystem.DsSettingsGroup(1) {
                    com.agclio.ui.designsystem.DsSettingsRow(
                        title = stringResource(R.string.agent_secondary_shared_server),
                        subtitle = stringResource(R.string.agent_secondary_shared_server_detail),
                        trailing = {
                            com.agclio.ui.designsystem.DsSwitch(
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
    val runtime by remember(context) { com.agclio.data.local.RuntimeEnvironments.observeCurrent(context) }
        .collectAsStateWithLifecycle(initialValue = com.agclio.data.local.RuntimeEnvironments.current(context))
    val auth = remember(context) { com.agclio.data.preferences.AuthPreferences.getInstance(context) }
    val remote by remember(auth) { auth.observeRemoteMode() }.collectAsStateWithLifecycle(initialValue = com.agclio.data.preferences.AuthPreferences.currentRemoteMode)
    val endpoint by auth.agyBridgeHttpUrl.collectAsStateWithLifecycle(initialValue = com.agclio.data.preferences.AuthPreferences.currentBridgeHttpUrl)
    return remember(runtime.id, remote, endpoint) { backend.mcpSettingsTarget() }
}

/** Official effective inventory; the shared panel handles file import/update/remove. */
