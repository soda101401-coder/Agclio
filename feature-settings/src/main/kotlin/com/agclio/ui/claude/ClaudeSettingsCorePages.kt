package com.agclio.ui.claude

import com.agclio.ui.settings.Hint
import com.agclio.ui.designsystem.DsInsetDivider
import com.agclio.ui.designsystem.DsInlineHint
import com.agclio.core.resources.R
import com.agclio.data.agent.claude.ClaudeStatus
import com.agclio.data.local.LocalTerminalManager
import com.agclio.data.preferences.AuthPreferences
import com.agclio.navigation.AppRoute
import com.agclio.navigation.LocalAppNavigator
import com.agclio.theme.AgclioDesign
import com.agclio.theme.QuotaRed
import com.agclio.ui.agents.agentStatusColor
import com.agclio.ui.cloud.OnAppResume
import com.agclio.ui.designsystem.DsActionPair
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsConfirmDialog
import com.agclio.ui.designsystem.DsDangerRow
import com.agclio.ui.designsystem.DsGroupedCard
import com.agclio.ui.designsystem.DsHintBanner
import com.agclio.ui.designsystem.DsOptionRow
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSectionHeader
import com.agclio.ui.designsystem.DsSegmentOption
import com.agclio.ui.designsystem.DsSettingsGroup
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsStatusTone
import com.agclio.ui.designsystem.DsSwitch
import com.agclio.ui.designsystem.DsTextField
import com.agclio.ui.settings.AgentCliPath
import com.agclio.ui.settings.AgentSettingAction
import com.agclio.ui.settings.SettingsContentCard
import com.agclio.ui.settings.SettingsSection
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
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
    val status by deps.account.status.collectAsStateWithLifecycle()
    val statusError by deps.account.statusError.collectAsStateWithLifecycle()
    val usage by deps.account.usage.collectAsStateWithLifecycle()
    val busy by deps.account.isBusy.collectAsStateWithLifecycle()
    val observedJob by deps.config.cliJob.collectAsStateWithLifecycle()
    val job = observedJob?.takeIf { com.agclio.data.preferences.AuthPreferences.isRemoteEndpoint() }
    val state by deps.account.state.collectAsStateWithLifecycle()
    var showLogin by remember { mutableStateOf(false) }

    val runtime by remember(context) { com.agclio.data.local.RuntimeEnvironments.observeCurrent(context) }
        .collectAsStateWithLifecycle(initialValue = com.agclio.data.local.RuntimeEnvironments.current(context))
    val quotaScope by deps.account.quotaScope.collectAsStateWithLifecycle()
    OnAppResume {
        if (com.agclio.data.preferences.AuthPreferences.isRemoteEndpoint()) {
            deps.account.refreshStatus()
        }
    }
    LaunchedEffect(runtime.id, quotaScope) {
        deps.config.refreshCliJob()
        if (com.agclio.data.preferences.AuthPreferences.isRemoteEndpoint()) {
            deps.account.refreshStatus()
        } else {
            com.agclio.data.session.RustBridgeControlStore.refreshPreflight(runtimeId = runtime.id)
            if (status == null) deps.account.refreshStatus()
        }
    }

    val managed = com.agclio.data.local.LocalCliJobs.available(context)
    val selectedJob by remember(runtime.id) { com.agclio.data.local.LocalCliJobs.observeJob(runtime.id, "claude") }.collectAsStateWithLifecycle(initialValue = null)
    val nativeJob = selectedJob?.takeIf { it.runtimeId == runtime.id && managed }
    val running = nativeJob?.running ?: (job?.running == true)
    val managedVersion = if (managed) com.agclio.ui.settings.managedCliVersion("claude", runtime) else null
    val installed = status?.installed == true || managedVersion != null
    val cliMissing = !installed && state == ClaudeStatus.NOT_INSTALLED
    val canManage = (managed && runtime.isInstalled && runtime.supportsStdio) || (com.agclio.data.preferences.AuthPreferences.isRemoteEndpoint() &&
        com.agclio.data.remote.RemoteServerManager.usesManagedRustClaudeComponent(context))
    val cliAction = com.agclio.ui.settings.cliComponentAction(canManage, installed, cliMissing,
        (nativeJob?.kind ?: job?.kind).takeIf { running })
    val showCliAction = cliAction != com.agclio.ui.settings.CliComponentAction.NONE
    val showUpdate = cliAction == com.agclio.ui.settings.CliComponentAction.UPDATE
    val hasJobFeedback = nativeJob != null || job != null
    val cliVersion = managedVersion?.takeUnless { it == "已安装" } ?: status?.version
    val statusColor = agentStatusColor(state)

    // Account is the first step once the CLI is installed or its status is still unknown.
    if (!cliMissing) SettingsSection(title = stringResource(R.string.claude_settings_screen_account)) {
        val auth = status?.auth
        if (auth?.loggedIn == true) {
            val rustAuthCatalog by com.agclio.data.session.RustBridgeControlStore.scopedAuthCatalog.collectAsStateWithLifecycle()
            val claudeAvatarUrl = remember(rustAuthCatalog) {
                com.agclio.data.session.RustBridgeControlStore.avatarUrlFor(com.agclio.domain.model.AgentKind.CLAUDE)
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
                        com.agclio.ui.agents.AccountAvatar(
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
                val authDiag = com.agclio.ui.agents.classifyAuthErrorDiagnostic(rawError = statusError)
                if (authDiag != null) {
                    DsHintBanner(
                        text = com.agclio.ui.agents.authErrorDiagnosticText(authDiag),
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

    // 2. Primary user task: Plan Usage
    val usageRefreshing by deps.account.isRefreshingUsage.collectAsStateWithLifecycle()
    val usageError by deps.account.usageError.collectAsStateWithLifecycle()
    val usageUpdatedAt by deps.account.usageUpdatedAt.collectAsStateWithLifecycle()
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
                usageError?.let { com.agclio.ui.settings.CliIssueSummary(stringResource(R.string.cli_panel_usage), it.toString()) }
                val u = observedUsage ?: return@SettingsContentCard
                val groups = com.agclio.data.agent.claude.ClaudeQuotaGroups.groupsForUsage(u)
                if (groups.isEmpty()) {
                    Hint(stringResource(R.string.claude_settings_screen_plan_limits_are_not_available_for_this))
                } else {
                    val all = groups.firstOrNull { it.id == com.agclio.data.agent.claude.ClaudeQuotaGroups.ALL }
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
                    DsInlineHint(text = err, tone = DsStatusTone.WARNING)
                }
            }
            if (showCliAction) {
                if (showUpdate) {
                    com.agclio.ui.settings.AgentCliUpdateAction(
                        "claude", runtime, cliVersion,
                        enabled = !running, busy = running, revision = nativeJob?.inventoryRevision ?: job?.exit_code,
                        local = nativeJob,
                        showLeadingDivider = true,
                    ) {
                        deps.config.startCliJob("update")
                    }
                } else {
                    DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
                    AgentSettingAction(
                        stringResource(R.string.claude_settings_screen_install_claude_code), DsRoundedIcons.Download,
                        enabled = !running, busy = running
                    ) {
                        deps.config.startCliJob("install")
                    }
                }
            }
            if (hasJobFeedback) {
                com.agclio.ui.settings.AgentCliJobFeedback(
                    job?.kind, running, job?.exit_code, job?.log.orEmpty(),
                    local = nativeJob,
                    inlineProgressHandled = showUpdate,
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
                        com.agclio.data.local.RuntimeEnvironments.current(context).id == runtime.id) {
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
    val settings by deps.config.settings.collectAsStateWithLifecycle()
    val models by deps.backend.modelInfos.collectAsStateWithLifecycle()
    val controlsFlow = remember(deps.backend, deps.config, deps.account) {
        deps.backend.observeDefaultChatOptions(deps.config, deps.account)
    }
    val controls by controlsFlow.collectAsStateWithLifecycle(initialValue = emptyList())
    LaunchedEffect(Unit) {
        deps.config.loadSettings()
        if (models.isEmpty()) deps.backend.refreshInfo(force = false)
        if (deps.account.status.value == null) deps.account.refreshStatus()
    }
    val model = (settings?.get("model") as? JsonPrimitive)?.content ?: "default"
    val mode = deps.config.defaultMode().orEmpty()

    com.agclio.ui.components.AgentCapabilitySettings(controls) { id, choice ->
        deps.backend.selectDefaultChatOption(deps.config, deps.account, controls, id, choice)
    }

    val defaultModelInfo = models.firstOrNull { it.value == model }
    var permissionModes by remember(settings, model, defaultModelInfo) { mutableStateOf<List<String>>(emptyList()) }
    LaunchedEffect(settings, model, defaultModelInfo) {
        permissionModes = if (settings == null) emptyList() else
            com.agclio.data.local.RustPermissionManager.catalog(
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
    val settings by deps.config.settings.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { deps.config.loadSettings() }
    if (settings == null) Hint(stringResource(R.string.claude_settings_screen_loading_settings))

    val context = LocalContext.current
    val localSandboxEnabled by remember(context) {
        com.agclio.data.local.LocalCliSandboxPrefs.observeEnabled(
            context,
            com.agclio.data.local.LocalCliSandboxAgent.CLAUDE
        )
    }.collectAsStateWithLifecycle()
    if (!AuthPreferences.currentRemoteMode) {
        SettingsSection(
            footer = stringResource(R.string.cli_panel_claude_sandbox_hint)
        ) {
            DsSettingsGroup(1) {
                DsSettingsRow(
                    title = stringResource(R.string.agclio_codex_settings_terminal_sandbox),
                    subtitle = stringResource(R.string.claude_settings_screen_sandbox_next_run),
                    onClick = {
                        com.agclio.data.local.LocalCliSandboxPrefs.setEnabled(
                            context,
                            com.agclio.data.local.LocalCliSandboxAgent.CLAUDE,
                            !localSandboxEnabled
                        )
                    },
                    trailing = {
                        DsSwitch(
                            checked = localSandboxEnabled,
                            onCheckedChange = { enabled ->
                                com.agclio.data.local.LocalCliSandboxPrefs.setEnabled(
                                    context,
                                    com.agclio.data.local.LocalCliSandboxAgent.CLAUDE,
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
        val sandbox by deps.config.sandbox.collectAsStateWithLifecycle()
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

    ClaudePermissionRules(config = deps.config)
}

/** Edit the user-level hooks object through the structured visual/JSON editor. */
@Composable
internal fun HooksPage(deps: ClaudeSettingsDeps) {
    val settings by deps.config.settings.collectAsStateWithLifecycle()
    val path by deps.config.settingsPath.collectAsStateWithLifecycle()
    val error by deps.config.settingsError.collectAsStateWithLifecycle()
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
    val settings by deps.config.settings.collectAsStateWithLifecycle()
    val path by deps.config.settingsPath.collectAsStateWithLifecycle()
    val error by deps.config.settingsError.collectAsStateWithLifecycle()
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
