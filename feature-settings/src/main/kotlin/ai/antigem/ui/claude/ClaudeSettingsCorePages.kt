package ai.antigem.ui.claude

import ai.antigem.core.resources.R
import ai.antigem.data.agent.claude.ClaudeStatus
import ai.antigem.data.local.LocalTerminalManager
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.navigation.AppRoute
import ai.antigem.navigation.LocalAppNavigator
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.QuotaRed
import ai.antigem.ui.agents.agentStatusColor
import ai.antigem.ui.cloud.OnAppResume
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsDangerRow
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsOptionRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.settings.AgentCliPath
import ai.antigem.ui.settings.AgentSettingAction
import ai.antigem.ui.settings.SettingsContentCard
import ai.antigem.ui.settings.SettingsSection
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

private val prettyJson = Json { prettyPrint = true }

// ======================================================================== Account & CLI

@Composable
internal fun AccountPage(deps: ClaudeSettingsDeps) {
    val context = LocalContext.current
    val navigator = LocalAppNavigator.current
    val status by deps.account.status.collectAsState()
    val statusError by deps.account.statusError.collectAsState()
    val usage by deps.account.usage.collectAsState()
    val busy by deps.account.isBusy.collectAsState()
    val observedJob by deps.config.cliJob.collectAsState()
    val job = observedJob?.takeIf { ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint() }
    val state by deps.account.state.collectAsState()
    var showLogin by remember { mutableStateOf(false) }

    val runtime by remember(context) { ai.antigem.data.local.RuntimeEnvironments.observeCurrent(context) }
        .collectAsState(initial = ai.antigem.data.local.RuntimeEnvironments.current(context))
    OnAppResume { deps.account.refreshStatus() }
    LaunchedEffect(runtime.id, ai.antigem.data.preferences.AuthPreferences.currentRemoteMode) {
        deps.config.refreshCliJob()
        deps.account.refreshStatus()
        deps.account.refreshUsage(force = true)
    }

    val managed = ai.antigem.data.local.LocalCliJobs.available(context)
    val selectedJob by remember(runtime.id) { ai.antigem.data.local.LocalCliJobs.observeJob(runtime.id, "claude") }.collectAsState(initial = null)
    val nativeJob = selectedJob?.takeIf { it.runtimeId == runtime.id && managed }
    val running = nativeJob?.running ?: (job?.running == true)
    val managedVersion = if (managed) ai.antigem.ui.settings.managedCliVersion("claude", runtime.id,
        nativeJob?.inventoryRevision ?: 0L) else null
    val installed = status?.installed == true || managedVersion != null
    val cliMissing = !installed && state == ClaudeStatus.NOT_INSTALLED
    val showCliAction = managed || status?.installed == true || cliMissing
    val hasJobFeedback = nativeJob != null || job != null
    val cliVersion = managedVersion?.takeUnless { it == "已安装" } ?: status?.version
    val statusColor = agentStatusColor(state)

    // Account is the first step once the CLI is installed or its status is still unknown.
    if (!cliMissing) SettingsSection(title = stringResource(R.string.claude_settings_screen_account)) {
        val auth = status?.auth
        if (auth?.loggedIn == true) {
            var claudeAvatarUrl by remember { mutableStateOf<String?>(null) }
            LaunchedEffect(auth.loggedIn, auth.email, runtime.id) {
                claudeAvatarUrl = if (!ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint()) {
                    ai.antigem.data.local.AgentAccountVault.extractAvatarUrlFromCredentials(
                        context,
                        ai.antigem.data.local.AgentAccountVault.VaultProvider.CLAUDE,
                    )
                } else null
            }
            DsSettingsGroup(1) {
                val accountSubtitle = listOfNotNull(
                    auth.subscriptionType?.let { stringResource(R.string.cli_panel_plan, it.replaceFirstChar { c -> c.uppercase() }) },
                    auth.authMethod?.let { stringResource(R.string.cli_panel_method, it) }
                ).joinToString(" · ").ifBlank { null }
                DsSettingsRow(
                    title = auth.email ?: stringResource(R.string.claude_settings_screen_signed_in),
                    subtitle = accountSubtitle,
                    leading = {
                        ai.antigem.ui.agents.AccountAvatar(
                            avatarUrl = claudeAvatarUrl,
                            email = auth.email.orEmpty(),
                            displayName = auth.email.orEmpty(),
                            size = 38.dp,
                            showVerifiedBadge = true,
                        )
                    }
                )
            }
        } else {
            SettingsContentCard {
                val authDiag = ai.antigem.ui.agents.classifyAuthErrorDiagnostic(rawError = statusError)
                if (authDiag != null) {
                    DsHintBanner(
                        text = ai.antigem.ui.agents.authErrorDiagnosticText(authDiag),
                        tone = DsStatusTone.WARNING
                    )
                    Spacer(Modifier.height(8.dp))
                } else if (!statusError.isNullOrBlank()) {
                    DsHintBanner(text = statusError!!, tone = DsStatusTone.DANGER)
                    Spacer(Modifier.height(8.dp))
                }
                Hint(stringResource(R.string.claude_settings_screen_sign_in_with_your_claude_subscription_or))
                Spacer(Modifier.height(8.dp))
                DsButton(
                    text = if (state == ClaudeStatus.SIGNING_IN) stringResource(R.string.claude_settings_screen_signing_in) else stringResource(R.string.claude_settings_screen_sign_in),
                    onClick = { showLogin = true },
                    kind = DsButtonKind.PRIMARY,
                    enabled = !state.isBlocking && state != ClaudeStatus.CHECKING && (!busy || state == ClaudeStatus.SIGNING_IN)
                )
            }
        }
    }

    if (!cliMissing && !ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint()) {
        ai.antigem.ui.agents.SavedAccountsVaultCard(
            provider = ai.antigem.data.local.AgentAccountVault.VaultProvider.CLAUDE,
            isSignedIn = status?.auth?.loggedIn == true,
            currentLabel = status?.auth?.email.orEmpty(),
            currentEmail = status?.auth?.email.orEmpty(),
            currentPlan = status?.auth?.subscriptionType.orEmpty(),
            refreshKey = runtime.id,
            onAfterSwitch = {
                deps.account.refreshStatus()
                deps.account.refreshUsage(force = true)
            },
        )
    }

    // 2. Primary user task: Plan Usage
    val usageRefreshing by deps.account.isRefreshingUsage.collectAsState()
    val usageError by deps.account.usageError.collectAsState()
    val usageUpdatedAt by deps.account.usageUpdatedAt.collectAsState()
    val observedUsage = deps.account.observedDefaultUsage(usage)
    if (!cliMissing && (observedUsage != null || usageRefreshing || usageError != null)) {
        val usageSubtitle = when {
            usageRefreshing -> stringResource(R.string.claude_settings_screen_updating)
            usageUpdatedAt > 0 -> stringResource(
                R.string.cli_panel_updated,
                java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date(usageUpdatedAt))
            )
            else -> null
        }
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
        ) {
            DsSectionHeader(
                title = stringResource(R.string.claude_settings_screen_plan_usage),
                subtitle = usageSubtitle,
            )
            SettingsContentCard {
                usageError?.let { ai.antigem.ui.settings.CliIssueSummary(stringResource(R.string.cli_panel_usage), it.toString()) }
                val u = observedUsage ?: return@SettingsContentCard
                val groups = ai.antigem.data.agent.claude.ClaudeQuotaGroups.groupsForUsage(u)
                if (groups.isEmpty()) {
                    Hint(stringResource(R.string.claude_settings_screen_plan_limits_are_not_available_for_this))
                } else {
                    val all = groups.firstOrNull { it.id == ai.antigem.data.agent.claude.ClaudeQuotaGroups.ALL }
                    all?.fiveHour?.let { UsageBar(stringResource(R.string.claude_settings_screen_five_hour_limit), 1.0 - it.remaining, formatReset(it.resetIso)) }
                    Spacer(Modifier.height(8.dp))
                    all?.weekly?.firstOrNull()?.let { UsageBar(stringResource(R.string.claude_settings_screen_weekly_limit_all), 1.0 - it.remaining, formatReset(it.resetIso)) }
                    groups.filterNot { it === all }.forEach { group ->
                        group.weekly.firstOrNull()?.let {
                            Spacer(Modifier.height(8.dp))
                            UsageBar(stringResource(R.string.claude_settings_screen_weekly_limit_scoped, group.title), 1.0 - it.remaining, formatReset(it.resetIso))
                        }
                    }
                }
            }
        }
    }

    // 3. Secondary: CLI & Runtime Environment (status, version, update, path)
    SettingsSection(title = "CLI & 运行环境") {
        DsGroupedCard {
            DsSettingsRow(
                title = "运行状态",
                subtitle = cliVersion?.let { "v$it" },
                icon = DsRoundedIcons.Terminal,
                trailing = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(statusColor)
                        )
                        Text(
                            text = state.label,
                            style = AgclioDesign.typography.rowSubtitle,
                            color = statusColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            )
            statusError?.takeIf { state in setOf(ClaudeStatus.BRIDGE_OFFLINE, ClaudeStatus.BRIDGE_OUTDATED, ClaudeStatus.ERROR) }?.let { err ->
                Box(Modifier.padding(start = AgclioDesign.spacing.lg, end = AgclioDesign.spacing.lg, bottom = AgclioDesign.spacing.sm)) {
                    DsHintBanner(text = err, tone = DsStatusTone.WARNING)
                }
            }
            if (showCliAction) {
                DsHairlineDivider()
                if (installed) {
                    ai.antigem.ui.settings.AgentCliUpdateAction(
                        "claude", runtime, cliVersion,
                        enabled = !running, busy = running, revision = nativeJob?.inventoryRevision ?: job?.exit_code,
                        local = nativeJob,
                    ) {
                        deps.config.startCliJob("update")
                    }
                } else {
                    AgentSettingAction(
                        stringResource(R.string.claude_settings_screen_install_claude_code), DsRoundedIcons.Download,
                        enabled = !running, busy = running
                    ) {
                        deps.config.startCliJob("install")
                    }
                }
            }
            if (hasJobFeedback) {
                ai.antigem.ui.settings.AgentCliJobFeedback(
                    job?.kind, running, job?.exit_code, job?.log.orEmpty(),
                    local = nativeJob,
                    inlineProgressHandled = installed,
                    applyHorizontalPadding = true,
                )
            }
        }
        AgentCliPath(status?.bin_path, popup = true)
    }

    // 4. Diagnostics & quick tools
    SettingsSection(
        title = stringResource(R.string.claude_cli_quick_tools_title),
        footer = stringResource(R.string.claude_cli_quick_tools_footer),
    ) {
        DsSettingsGroup(1) {
            DsSettingsRow(
                title = stringResource(R.string.claude_cli_doctor_title),
                subtitle = stringResource(R.string.claude_cli_doctor_subtitle),
                icon = DsRoundedIcons.Terminal,
                showChevron = true,
                enabled = installed && !running && !AuthPreferences.currentRemoteMode,
                onClick = {
                    if (!AuthPreferences.isRemoteEndpoint() &&
                        ai.antigem.data.local.RuntimeEnvironments.current(context).id == runtime.id) {
                        LocalTerminalManager.createNewSession(
                            context = context.applicationContext,
                            workingDir = runtime.homePath,
                            initialCommand = "claude doctor",
                            sessionTitle = "claude doctor",
                        )
                        navigator.navigateTo(AppRoute.Terminal)
                    }
                },
            )
        }
    }

    // 5. Danger Zone anchored at bottom of AccountPage
    var confirmLogout by remember { mutableStateOf(false) }
    if (status?.auth?.loggedIn == true) {
        DsDangerRow(
            label = stringResource(R.string.accounts_ui_sign_out),
            icon = DsRoundedIcons.Logout,
            enabled = !busy,
            onClick = { confirmLogout = true },
        )
    }
    if (confirmLogout) {
        DsConfirmDialog(
            title = stringResource(R.string.accounts_ui_sign_out),
            message = stringResource(R.string.cli_panel_signout),
            confirmLabel = stringResource(R.string.accounts_ui_sign_out),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onDismiss = { confirmLogout = false },
            onConfirm = {
                confirmLogout = false
                deps.account.logout()
            }
        )
    }

    if (showLogin) ClaudeLoginDialog(deps.account) { showLogin = false }
}

// ======================================================================== Chat defaults

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DefaultsPage(deps: ClaudeSettingsDeps) {
    val settings by deps.config.settings.collectAsState()
    val models by deps.backend.modelInfos.collectAsState()
    val controlsFlow = remember(deps.backend, deps.config, deps.account) {
        deps.backend.observeDefaultChatOptions(deps.config, deps.account)
    }
    val controls by controlsFlow.collectAsState(initial = emptyList())
    LaunchedEffect(Unit) {
        deps.config.loadSettings()
        if (models.isEmpty()) deps.backend.refreshInfo(force = false)
        if (deps.account.status.value == null) deps.account.refreshStatus()
    }
    val model = (settings?.get("model") as? JsonPrimitive)?.content ?: "default"
    val mode = deps.config.defaultMode().orEmpty()

    ai.antigem.ui.components.AgentCapabilitySettings(controls) { id, choice ->
        deps.backend.selectDefaultChatOption(deps.config, deps.account, controls, id, choice)
    }

    val defaultModelInfo = models.firstOrNull { it.value == model }
    var permissionModes by remember(settings, model, defaultModelInfo) { mutableStateOf<List<String>>(emptyList()) }
    LaunchedEffect(settings, model, defaultModelInfo) {
        permissionModes = if (settings == null) emptyList() else
            ai.antigem.data.local.RustPermissionManager.catalog(
                source = "claude",
                claudeContext = org.json.JSONObject().put("currentMode", mode)
                    .put("supportsAutoMode", defaultModelInfo?.supportsAutoMode == true)
            )?.options.orEmpty().filter { it.supported }.map { it.id }
    }
    if (permissionModes.isNotEmpty()) {
        DsGroupedCard {
            DsOptionRow(
                title = stringResource(R.string.claude_settings_screen_default_permission_mode),
                subtitle = permissionModeDescription(mode).takeIf { it.isNotBlank() },
                options = permissionModes.map { DsSegmentOption(it, permissionModeLabel(it)) },
                selected = mode,
                onSelect = { deps.config.setDefaultMode(it) }
            )
        }
    }
}

// ======================================================================== Permission rules

@Composable
internal fun PermissionsPage(deps: ClaudeSettingsDeps) {
    val settings by deps.config.settings.collectAsState()
    LaunchedEffect(Unit) { deps.config.loadSettings() }
    var newRule by remember { mutableStateOf("") }
    var behavior by remember { mutableStateOf("allow") }
    if (settings == null) Hint(stringResource(R.string.claude_settings_screen_loading_settings))

    val context = LocalContext.current
    val localSandboxEnabled by remember(context) {
        ai.antigem.data.local.LocalCliSandboxPrefs.observeEnabled(
            context,
            ai.antigem.data.local.LocalCliSandboxAgent.CLAUDE
        )
    }.collectAsState()
    if (!AuthPreferences.currentRemoteMode) {
        SettingsSection(
            footer = stringResource(R.string.cli_panel_claude_sandbox_hint)
        ) {
            DsSettingsGroup(1) {
                DsSettingsRow(
                    title = stringResource(R.string.agclio_codex_settings_terminal_sandbox),
                    subtitle = stringResource(R.string.claude_settings_screen_sandbox_next_run),
                    onClick = {
                        ai.antigem.data.local.LocalCliSandboxPrefs.setEnabled(
                            context,
                            ai.antigem.data.local.LocalCliSandboxAgent.CLAUDE,
                            !localSandboxEnabled
                        )
                    },
                    trailing = {
                        DsSwitch(
                            checked = localSandboxEnabled,
                            onCheckedChange = { enabled ->
                                ai.antigem.data.local.LocalCliSandboxPrefs.setEnabled(
                                    context,
                                    ai.antigem.data.local.LocalCliSandboxAgent.CLAUDE,
                                    enabled
                                )
                            }
                        )
                    }
                )
            }
        }
    }
    if (AuthPreferences.currentRemoteMode || localSandboxEnabled) {
        // The bridge reports prerequisite evidence, not a guarantee of effective isolation.
        val sandbox by deps.config.sandbox.collectAsState()
        LaunchedEffect(Unit) { deps.config.loadSandbox() }
        val sandboxUnconfirmed = !AuthPreferences.currentRemoteMode && sandbox?.verified != true
        val sandboxEnabled = !sandboxUnconfirmed && settings != null && (sandbox?.available == true || sandbox?.enabled == true)
        val sandboxSubtitle = when {
            sandboxUnconfirmed -> stringResource(R.string.claude_settings_screen_sandbox_state_unconfirmed)
            sandbox == null -> stringResource(R.string.claude_settings_screen_checking_whether_the_sandbox_can_run_on)
            sandbox?.available == true -> stringResource(R.string.claude_settings_screen_run_claude_s_shell_commands_in_an)
            else -> stringResource(R.string.claude_settings_screen_not_available_here_auto_mode_already_asks, (sandbox?.reason ?: stringResource(R.string.cli_panel_reason_unknown)).toString())
        }
        DsSettingsGroup(1) {
            DsSettingsRow(
                title = stringResource(R.string.claude_settings_screen_sandbox_commands),
                subtitle = sandboxSubtitle,
                enabled = sandboxEnabled,
                onClick = { deps.config.setSandboxEnabled(sandbox?.enabled != true) },
                trailing = {
                    if (!sandboxUnconfirmed) {
                        DsSwitch(
                            checked = sandbox?.enabled == true,
                            enabled = sandboxEnabled,
                            onCheckedChange = { deps.config.setSandboxEnabled(it) }
                        )
                    }
                }
            )
        }
    }

    var addRuleExpanded by remember { mutableStateOf(false) }
    var expandedRuleGroups by remember { mutableStateOf(setOf<String>()) }
    DsSettingsGroup(1) {
        DsSettingsRow(
            title = stringResource(R.string.claude_settings_screen_add_a_rule),
            icon = DsRoundedIcons.Add,
            expanded = addRuleExpanded,
            onClick = { addRuleExpanded = !addRuleExpanded }
        )
    }
    DsExpandableContent(expanded = addRuleExpanded) {
        SettingsSection(footer = stringResource(R.string.claude_settings_screen_rules_use_the_cli_syntax_bash_npm)) {
            SettingsContentCard {
                DsTextField(
                    value = newRule,
                    onValueChange = { newRule = it },
                    placeholder = stringResource(R.string.claude_settings_screen_bash_npm_run_test),
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(6.dp))
                DsOptionRow(
                    title = stringResource(R.string.claude_settings_screen_add_a_rule),
                    options = listOf(
                        DsSegmentOption("allow", stringResource(R.string.settings_dialog_allow)),
                        DsSegmentOption("ask", stringResource(R.string.settings_dialog_ask)),
                        DsSegmentOption("deny", stringResource(R.string.settings_dialog_deny))
                    ),
                    selected = behavior,
                    onSelect = { behavior = it }
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    DsButton(
                        text = stringResource(R.string.browser_screen_add),
                        onClick = {
                            deps.config.addRule(behavior, newRule)
                            newRule = ""
                        },
                        kind = DsButtonKind.PRIMARY,
                        enabled = newRule.isNotBlank()
                    )
                }
            }
        }
    }
    val ruleGroups = listOf("allow" to "允许规则", "ask" to "询问规则", "deny" to "拒绝规则")
    DsSettingsGroup(ruleGroups.size) { i ->
        val (b, title) = ruleGroups[i]
        val rules = deps.config.rules(b)
        val isOpen = b in expandedRuleGroups
        Column {
            DsSettingsRow(
                title = title,
                icon = DsRoundedIcons.Security,
                trailingText = "${rules.size} 条",
                expanded = isOpen,
                onClick = { expandedRuleGroups = if (isOpen) expandedRuleGroups - b else expandedRuleGroups + b }
            )
            DsExpandableContent(expanded = isOpen) {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                    if (rules.isEmpty()) Hint(stringResource(R.string.claude_settings_screen_no_rules))
                    rules.forEach { rule ->
                        Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(rule, style = AgclioDesign.typography.codeInline, modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                            DsIconButton(
                                icon = DsRoundedIcons.Delete,
                                label = stringResource(R.string.browser_screen_remove),
                                tint = QuotaRed.copy(alpha = 0.8f),
                                onClick = { deps.config.removeRule(b, rule) }
                            )
                        }
                    }
                }
            }
        }
    }
}

/** Edit the user-level hooks object through the structured visual/JSON editor. */
@Composable
internal fun HooksPage(deps: ClaudeSettingsDeps) {
    val settings by deps.config.settings.collectAsState()
    val path by deps.config.settingsPath.collectAsState()
    val error by deps.config.settingsError.collectAsState()
    val hooks = settings?.get("hooks") ?: JsonObject(emptyMap())
    var saving by remember(settings) { mutableStateOf(false) }
    val uri = androidx.compose.ui.platform.LocalUriHandler.current
    LaunchedEffect(deps.config) { deps.config.loadSettings() }
    LaunchedEffect(deps.config) {
        deps.config.messages.collect { saving = false }
    }

    error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
    if (settings != null && error == null) {
        androidx.compose.runtime.key(deps.config, path) {
            ClaudeStructuredHooksEditor(
                hooks = hooks,
                saving = saving,
                onSave = { updated ->
                    if (!saving && deps.config.settings.value == settings &&
                        deps.config.settingsPath.value == path && deps.config.settingsError.value == null) {
                        saving = true
                        deps.config.setValue("hooks", updated)
                    }
                },
                onReload = {
                    saving = false
                    deps.config.loadSettings()
                },
            )
        }
    }

    // Secondary: config path & official docs demoted below editor
    SettingsSection(
        title = "配置与文档",
        footer = stringResource(R.string.claude_hooks_scope),
    ) {
        DsSettingsGroup(1) {
            DsSettingsRow(
                title = "官方文档",
                subtitle = "code.claude.com/docs/en/hooks",
                icon = DsRoundedIcons.External,
                showChevron = true,
                onClick = { uri.openUri("https://code.claude.com/docs/en/hooks") },
            )
        }
        AgentCliPath(path, title = "配置文件路径")
    }
}

// ======================================================================== Advanced

@Composable
internal fun AdvancedPage(deps: ClaudeSettingsDeps) {
    val resources = LocalResources.current
    val settings by deps.config.settings.collectAsState()
    val path by deps.config.settingsPath.collectAsState()
    val error by deps.config.settingsError.collectAsState()
    var text by remember { mutableStateOf("") }
    var parseError by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { deps.config.loadSettings() }
    LaunchedEffect(settings) { settings?.let { text = prettyJson.encodeToString(JsonObject.serializer(), it) } }

    val snapshot = settings
    if (snapshot != null) {
        val env = snapshot["env"]
        val current = (env as? JsonObject)?.get("USE_BUILTIN_RIPGREP")
        val supported = (env == null || env is JsonObject) &&
            (current == null || current == JsonPrimitive("0") || current == JsonPrimitive("1"))
        val clean = text == prettyJson.encodeToString(JsonObject.serializer(), snapshot)
        val ripgrepFooter = when {
            !supported -> stringResource(R.string.claude_system_ripgrep_custom)
            !clean -> stringResource(R.string.claude_system_ripgrep_unsaved)
            else -> null
        }
        SettingsSection(footer = ripgrepFooter) {
            DsSettingsGroup(1) {
                val checked = current == JsonPrimitive("0")
                val rowEnabled = supported && clean && error == null
                DsSettingsRow(
                    title = stringResource(R.string.claude_system_ripgrep),
                    subtitle = stringResource(R.string.claude_system_ripgrep_detail),
                    enabled = rowEnabled,
                    onClick = { deps.config.setSystemRipgrep(snapshot, !checked) },
                    trailing = {
                        DsSwitch(
                            checked = checked,
                            enabled = rowEnabled,
                            onCheckedChange = { deps.config.setSystemRipgrep(snapshot, it) }
                        )
                    }
                )
            }
        }
        val compactPct = ((env as? JsonObject)?.get("CLAUDE_AUTOCOMPACT_PCT_OVERRIDE") as? JsonPrimitive)?.content.orEmpty()
        SettingsSection(
            title = stringResource(R.string.claude_advanced_compaction_threshold),
            footer = stringResource(R.string.claude_advanced_compaction_threshold_detail)
        ) {
            SettingsContentCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    listOf(stringResource(R.string.settings_dialog_default) to "", "60%" to "60", "75%" to "75", "85%" to "85").forEach { (label, value) ->
                        DsButton(
                            text = label,
                            kind = if (compactPct == value) DsButtonKind.PRIMARY else DsButtonKind.SECONDARY,
                            enabled = (env == null || env is JsonObject) && clean && error == null,
                            onClick = {
                                val nextEnv = buildJsonObject {
                                    (env as? JsonObject)?.forEach { (k, v) ->
                                        if (k != "CLAUDE_AUTOCOMPACT_PCT_OVERRIDE") put(k, v)
                                    }
                                    if (value.isNotEmpty()) put("CLAUDE_AUTOCOMPACT_PCT_OVERRIDE", JsonPrimitive(value))
                                }
                                val nextRoot = buildJsonObject {
                                    snapshot.forEach { (k, v) ->
                                        if (k != "env") put(k, v)
                                    }
                                    if (nextEnv.isNotEmpty()) put("env", nextEnv)
                                }
                                val feedback = if (value.isEmpty()) {
                                    resources.getString(R.string.claude_advanced_compaction_default_saved)
                                } else {
                                    resources.getString(R.string.claude_advanced_compaction_threshold_saved, label)
                                }
                                deps.config.saveSettings(nextRoot, feedback)
                            },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }
    SettingsSection(title = "settings.json") {
        error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
        DsTextField(
            value = text,
            onValueChange = {
                text = it
                parseError = null
            },
            placeholder = "{ }",
            singleLine = false,
            minLines = 12,
            modifier = Modifier.fillMaxWidth().heightIn(min = 320.dp),
            isError = parseError != null
        )
        parseError?.let { Text(it, color = QuotaRed, style = AgclioDesign.typography.rowSubtitle) }
        DsActionPair(
            secondaryLabel = stringResource(R.string.browser_screen_reload),
            primaryLabel = stringResource(R.string.claude_settings_screen_validate_save),
            onSecondary = { deps.config.loadSettings() },
            onPrimary = {
                val parsed: JsonElement? = runCatching { Json.parseToJsonElement(text) }.getOrElse {
                    parseError = resources.getString(R.string.claude_hooks_json_invalid, it.message)
                    null
                }
                when (parsed) {
                    null -> Unit
                    is JsonObject -> deps.config.saveSettings(parsed, resources.getString(R.string.claude_advanced_settings_saved))
                    else -> parseError = resources.getString(R.string.claude_advanced_settings_object_required)
                }
            },
        )
    }

    AgentCliPath(path, title = stringResource(R.string.claude_advanced_config_file_path))
}
