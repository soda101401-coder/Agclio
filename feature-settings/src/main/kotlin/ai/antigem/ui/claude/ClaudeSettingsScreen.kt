package ai.antigem.ui.claude

import ai.antigem.data.preferences.AuthPreferences
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.navigationBars
import ai.antigem.ui.designsystem.DsSectionHeader

import ai.antigem.ui.components.AppToastHelper

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsDisclosureHeader
import ai.antigem.ui.cloud.OnAppResume
import ai.antigem.ui.settings.AgentMcpHeader
import ai.antigem.ui.settings.AgentMcpPresets
import ai.antigem.ui.settings.AgentMcpPresetUi
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsActivityIndicator

import ai.antigem.ui.settings.AgentSettingAction
import ai.antigem.ui.settings.AgentCliPath
import ai.antigem.ui.settings.AgentModeSetting
import ai.antigem.ui.settings.SettingsDesign
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Logout
import ai.antigem.theme.AntiGemDesign

import ai.antigem.ui.agents.agentStatusColor
import ai.antigem.ui.designsystem.SettingsRowItem
import ai.antigem.ui.designsystem.SettingsRowList

import ai.antigem.theme.AppColors


import ai.antigem.core.resources.R
import ai.antigem.ui.settings.SettingsContentCard
import ai.antigem.data.agent.agy.AgyNativePluginManager
import ai.antigem.ui.settings.AgentCatalogText
import ai.antigem.ui.settings.AgyPluginLogo
import ai.antigem.ui.settings.CatalogLogoResolver
import androidx.compose.ui.res.stringResource
import ai.antigem.ui.components.bouncyVerticalScroll
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.outlined.Add
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsSearchField
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.data.agent.claude.ClaudeAccountManager
import ai.antigem.data.agent.claude.ClaudeStatus
import ai.antigem.data.agent.claude.ClaudeChatBackend
import ai.antigem.data.agent.claude.ClaudeConfigManager
import ai.antigem.data.agent.claude.ClaudeMcpAddRequest
import ai.antigem.data.agent.claude.ClaudePluginAction
import ai.antigem.data.agent.claude.ClaudePreferences
import ai.antigem.theme.QuotaAmber
import ai.antigem.theme.QuotaGreen
import ai.antigem.theme.QuotaRed
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Pages of the Claude Code settings. */
enum class ClaudeSettingsPage(val titleRes: Int, val subtitleRes: Int) {
    ACCOUNT(R.string.agent_settings_account_cli, R.string.agent_settings_sign_in_plan_usage_install_and_update_claude_code),
    DEFAULTS(R.string.agent_settings_chat_defaults, R.string.agent_settings_model_effort_thinking_permission_mode_output_style),
    PROVIDERS(R.string.agent_settings_custom_providers, R.string.agent_settings_openrouter_kimi_and_other_anthropic_compatible_apis),
    PERMISSIONS(R.string.agent_settings_permission_rules, R.string.agent_settings_what_claude_may_do_without_asking),
    MCP(R.string.agent_settings_mcp_servers, R.string.claude_settings_screen_tools_claude_can_call),
    PLUGINS(R.string.android_dev_screen_plugins, R.string.agent_settings_installed_plugins_catalog_and_marketplaces),
    SKILLS(R.string.agent_settings_skills, R.string.agent_settings_add_skills_from_github_update_or_remove_them),
    MEMORY(R.string.agent_settings_memory, R.string.agent_settings_instructions_claude_md_and_the_notes_claude_saved),
    HOOKS(R.string.slash_hooks_label, R.string.slash_hooks_description),
    ADVANCED(R.string.agent_settings_advanced, R.string.agent_settings_edit_claude_settings_json_directly)
}

/** Holder passed from the ViewModel into settings. */
class ClaudeSettingsDeps(
    val account: ClaudeAccountManager,
    val config: ClaudeConfigManager,
    val backend: ClaudeChatBackend,
    val prefs: ClaudePreferences
)

private val prettyJson = Json { prettyPrint = true }

/** Claude Code's own settings page: a list of rows, each opening one page (Settings → Claude Code). */
@Composable
fun ClaudeSettingsGroup(deps: ClaudeSettingsDeps, cardBg: Color, header: (@Composable () -> Unit)? = null, onOpen: (ClaudeSettingsPage) -> Unit) {
    val status by deps.account.status.collectAsState()
    val settings by deps.config.settings.collectAsState()
    val mcp by deps.config.mcpServers.collectAsState()
    LaunchedEffect(Unit) {
        if (status == null) deps.account.refreshStatus()
        if (settings == null) deps.config.loadSettings()
    }
    val state by deps.account.state.collectAsState()
    val auth = status?.auth
    val accountBadge = when (state) {
        ClaudeStatus.READY -> auth?.subscriptionType?.let { ai.antigem.ui.agents.claudePlanLabel(it) } ?: "已登录"
        ClaudeStatus.SIGNED_OUT -> "未登录"
        else -> state.label
    }
    val accountColor = agentStatusColor(state)
    val providers by deps.backend.providers.collectAsState()
    val allowCount = settings?.let { deps.config.rules("allow").size } ?: 0
    @Composable
    fun row(page: ClaudeSettingsPage, icon: androidx.compose.ui.graphics.vector.ImageVector, value: String? = null, valueColor: Color? = null) =
        SettingsRowItem(icon, AppColors.primary, stringResource(page.titleRes), value, valueColor,
            leading = if (page == ClaudeSettingsPage.ACCOUNT) {
                @Composable { ai.antigem.ui.components.AgentBrandLogo(ai.antigem.domain.model.AgentKind.CLAUDE, size = ai.antigem.ui.components.BrandLogoSizes.Settings) }
            } else null
        ) { onOpen(page) }
    SettingsRowList(
        cardBg = cardBg,
        header = header,
        groupLabels = listOf(
            stringResource(R.string.settings_group_account_service),
            "权限与扩展"
        ),
        groups = listOf(
            listOf(
                row(ClaudeSettingsPage.ACCOUNT, DsRoundedIcons.Account, accountBadge, accountColor),
                row(ClaudeSettingsPage.PROVIDERS, DsRoundedIcons.Model, providers.size.takeIf { it > 0 }?.let { "已添加 $it 个" })
            ),
            listOf(
                row(ClaudeSettingsPage.DEFAULTS, DsRoundedIcons.Settings),
                row(ClaudeSettingsPage.PERMISSIONS, DsRoundedIcons.Security, allowCount.takeIf { it > 0 }?.let { "已允许 $it 条" }),
                row(ClaudeSettingsPage.MCP, DsRoundedIcons.Mcp, mcp.size.takeIf { it > 0 }?.let { "$it 个服务" }),
                row(ClaudeSettingsPage.SKILLS, DsRoundedIcons.Skills),
                row(ClaudeSettingsPage.PLUGINS, DsRoundedIcons.Extensions),
                row(ClaudeSettingsPage.MEMORY, DsRoundedIcons.Memory)
            )
        ),
        collapsibleLabel = stringResource(R.string.settings_group_advanced),
        collapsibleItems = listOf(
            row(ClaudeSettingsPage.HOOKS, DsRoundedIcons.Code),
            row(ClaudeSettingsPage.ADVANCED, DsRoundedIcons.Code)
        )
    )
}

/** One Claude settings page (the settings top bar shows its title); [onBack] returns to the main settings menu. */
@Composable
fun ClaudeSettingsScreen(
    deps: ClaudeSettingsDeps,
    page: ClaudeSettingsPage,
    mcpConversation: ai.antigem.domain.model.Conversation? = null,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    BackHandler { onBack() }
    LaunchedEffect(Unit) {
        deps.config.messages.collect { AppToastHelper.showToast(it) }
    }
    val runtime by remember(context) { ai.antigem.data.local.RuntimeEnvironments.observeCurrent(context) }
        .collectAsState(initial = ai.antigem.data.local.RuntimeEnvironments.current(context))
    val auth = remember(context) { ai.antigem.data.preferences.AuthPreferences.getInstance(context) }
    val remote by remember(auth) { auth.observeRemoteMode() }.collectAsState(initial = ai.antigem.data.preferences.AuthPreferences.currentRemoteMode)
    val endpoint by auth.agyBridgeHttpUrl.collectAsState(initial = ai.antigem.data.preferences.AuthPreferences.currentBridgeHttpUrl)
    // the plugin catalog is a lazy list of its own (thousands of entries); every other page scrolls as a whole
    if (page == ClaudeSettingsPage.PLUGINS) {
        androidx.compose.runtime.key(runtime.id, remote, endpoint) { PluginsPage(deps) }
        return
    }
    Column(
        Modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState()).navigationBarsPadding().padding(SettingsDesign.PageGutter),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        androidx.compose.runtime.key(runtime.id, remote, endpoint) {
            when (page) {
            ClaudeSettingsPage.ACCOUNT -> AccountPage(deps)
            ClaudeSettingsPage.DEFAULTS -> DefaultsPage(deps)
            ClaudeSettingsPage.PROVIDERS -> ProvidersPage(deps)
            ClaudeSettingsPage.PERMISSIONS -> PermissionsPage(deps)
            ClaudeSettingsPage.MCP -> McpPage(deps, mcpConversation)
            ClaudeSettingsPage.PLUGINS -> Unit
            ClaudeSettingsPage.SKILLS -> ai.antigem.ui.settings.AgentSkillsPanel(ai.antigem.domain.model.AgentKind.CLAUDE, AppColors.primary)
            ClaudeSettingsPage.MEMORY -> {
                val project by ai.antigem.data.daemon.IdeDaemonManager.activeProject.collectAsState()
                androidx.compose.runtime.key(project?.path) { MemoryPage(deps) }
            }
            ClaudeSettingsPage.HOOKS -> HooksPage(deps)
            ClaudeSettingsPage.ADVANCED -> AdvancedPage(deps)
            }
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    DsSectionHeader(text)
}

@Composable
private fun Hint(text: String) {
    Text(text, style = AntiGemDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

private fun activeProjectPath(): String? =
    ai.antigem.data.daemon.IdeDaemonManager.activeProject.value?.path?.removePrefix("file://")?.takeIf { it.isNotBlank() }

/** Edit the user-level hooks object through the existing native settings interface. */
@Composable
private fun HooksPage(deps: ClaudeSettingsDeps) {
    val settings by deps.config.settings.collectAsState()
    val path by deps.config.settingsPath.collectAsState()
    val error by deps.config.settingsError.collectAsState()
    val hooks = settings?.get("hooks") ?: JsonObject(emptyMap())
    val original = prettyJson.encodeToString(JsonElement.serializer(), hooks)
    var text by remember(settings) { mutableStateOf(original) }
    var parseError by remember(settings) { mutableStateOf<String?>(null) }
    val uri = androidx.compose.ui.platform.LocalUriHandler.current
    LaunchedEffect(deps.config) { deps.config.loadSettings() }

    AgentCliPath(path, title = "配置文件路径")
    error?.let { Text(it, color = QuotaRed, style = AntiGemDesign.typography.rowSubtitle) }
    if (settings != null && error == null) {
        val events = (hooks as? JsonObject)?.keys.orEmpty()
        SettingsContentCard {
            SectionTitle(stringResource(R.string.slash_hooks_label))
            Hint(if (events.isEmpty()) "用户配置未声明钩子事件。" else events.joinToString(" · "))
            DsTextField(
                value = text,
                onValueChange = { text = it; parseError = null },
                placeholder = "{ }",
                singleLine = false,
                minLines = 12,
                modifier = Modifier.fillMaxWidth().heightIn(min = 240.dp),
                isError = parseError != null
            )
            parseError?.let { Text(it, color = QuotaRed, style = AntiGemDesign.typography.rowSubtitle) }
            DsButton(
                text = stringResource(R.string.claude_settings_screen_validate_save),
                kind = DsButtonKind.PRIMARY,
                enabled = text != original,
                onClick = {
                    val parsed = runCatching { Json.parseToJsonElement(text) }.getOrElse {
                        parseError = "JSON 无效：${it.message}"
                        null
                    }
                    if (parsed is JsonObject) deps.config.setValue("hooks", parsed)
                    else if (parsed != null) parseError = "hooks 必须是 JSON 对象"
                }
            )
        }
    }
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        DsButton(
            text = stringResource(R.string.browser_screen_reload),
            kind = DsButtonKind.SECONDARY,
            onClick = { text = original; parseError = null; deps.config.loadSettings() }
        )
        DsButton(
            text = "官方文档",
            kind = DsButtonKind.TEXT,
            size = ai.antigem.ui.designsystem.DsButtonSize.STANDARD,
            onClick = { uri.openUri("https://code.claude.com/docs/en/hooks") }
        )
    }
}

// ======================================================================== Account & CLI

@Composable
private fun AccountPage(deps: ClaudeSettingsDeps) {
    val context = LocalContext.current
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

    SettingsContentCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            ai.antigem.ui.components.AgentBrandLogo(agent = ai.antigem.domain.model.AgentKind.CLAUDE, size = ai.antigem.ui.components.BrandLogoSizes.Detail, tone = ai.antigem.ui.components.BrandLogoTone.BrandColor, contentDescription = "Claude Code")
            Spacer(Modifier.width(12.dp))
            Text("Claude Code CLI", style = AntiGemDesign.typography.rowTitle, modifier = Modifier.weight(1f))
        }
        when (state) {
            ClaudeStatus.CHECKING -> DsLoadingRow(stringResource(R.string.bridge_ui_checking))
            ClaudeStatus.BRIDGE_OFFLINE, ClaudeStatus.BRIDGE_OUTDATED, ClaudeStatus.ERROR -> {
                Text(state.label, color = agentStatusColor(state), style = AntiGemDesign.typography.rowTitle)
                statusError?.let { Hint(it) }
            }
            ClaudeStatus.NOT_INSTALLED -> Text(stringResource(R.string.claude_settings_screen_claude_code_not_found_on_this_device), style = AntiGemDesign.typography.rowSubtitle, color = agentStatusColor(state))
            else -> {
                Text(status?.version ?: stringResource(R.string.claude_settings_screen_installed), style = AntiGemDesign.typography.rowSubtitle)
                AgentCliPath(status?.bin_path)
            }
        }
        Spacer(Modifier.height(8.dp))
        val managed = ai.antigem.data.local.LocalCliJobs.available(context)
        val selectedJob by remember(runtime.id) { ai.antigem.data.local.LocalCliJobs.observeJob(runtime.id, "claude") }.collectAsState(initial = null)
        val nativeJob = selectedJob?.takeIf { it.runtimeId == runtime.id && managed }
        val running = nativeJob?.running ?: (job?.running == true)
        val managedVersion = if (managed) ai.antigem.ui.settings.managedCliVersion("claude", runtime.id,
            nativeJob?.inventoryRevision ?: 0L) else null
        val installed = status?.installed == true || managedVersion != null
        if (managed || status?.installed == true || (!installed && state == ClaudeStatus.NOT_INSTALLED)) {
            if (installed) {
                ai.antigem.ui.settings.AgentCliUpdateAction("claude", runtime, managedVersion?.takeUnless { it == "已安装" } ?: status?.version,
                    enabled = !running, busy = running, revision = nativeJob?.inventoryRevision ?: job?.exit_code) {
                    deps.config.startCliJob("update")
                }
            } else {
                AgentSettingAction(stringResource(R.string.claude_settings_screen_install_claude_code), DsRoundedIcons.Download,
                    enabled = !running, busy = running) {
                    deps.config.startCliJob("install")
                }
            }
        }
        ai.antigem.ui.settings.AgentCliJobFeedback(job?.kind, running, job?.exit_code, job?.log.orEmpty(), agent = "claude", local = nativeJob)
    }

    SettingsContentCard {
        Text(stringResource(R.string.claude_settings_screen_account), fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(6.dp))
        val auth = status?.auth
        if (auth?.loggedIn == true) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(36.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) {
                    Text((auth.email?.firstOrNull()?.uppercaseChar() ?: 'C').toString(), color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.Bold)
                }
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(auth.email ?: stringResource(R.string.claude_settings_screen_signed_in), style = AntiGemDesign.typography.rowTitle)
                    Hint(listOfNotNull(auth.subscriptionType?.let { "套餐：${it.replaceFirstChar { c -> c.uppercase() }}" },
                        auth.authMethod?.let { "通过 $it" }).joinToString(" · "))
                }
            }
            AgentSettingAction(stringResource(R.string.accounts_ui_sign_out), DsRoundedIcons.Logout,
                enabled = !busy, destructive = true) { deps.account.logout() }
        } else {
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

    val usageRefreshing by deps.account.isRefreshingUsage.collectAsState()
    val usageError by deps.account.usageError.collectAsState()
    val usageUpdatedAt by deps.account.usageUpdatedAt.collectAsState()
    if (usage != null || usageRefreshing || usageError != null) {
        SettingsContentCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.claude_settings_screen_plan_usage), fontWeight = FontWeight.Bold)
                    Hint(
                        when {
                            usageRefreshing -> stringResource(R.string.claude_settings_screen_updating)
                            usageUpdatedAt > 0 -> "更新于 " + java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date(usageUpdatedAt))
                            else -> ""
                        }
                    )
                }
            }
            usageError?.let { DsHintBanner(text = stringResource(R.string.claude_settings_screen_could_not_update, it.toString()), tone = DsStatusTone.DANGER) }
            val u = usage ?: return@SettingsContentCard
            val rl = u.rate_limits
            if (rl == null || !u.rate_limits_available) {
                Hint(stringResource(R.string.claude_settings_screen_plan_limits_are_not_available_for_this))
            } else {
                rl.five_hour?.let { UsageBar(stringResource(R.string.claude_settings_screen_five_hour_limit), (it.utilization ?: 0.0) / 100.0, formatReset(it.resets_at)) }
                Spacer(Modifier.height(8.dp))
                rl.seven_day?.let { UsageBar(stringResource(R.string.claude_settings_screen_weekly_limit_all), (it.utilization ?: 0.0) / 100.0, formatReset(it.resets_at)) }
                // a model's own weekly share (Fable on Max), on top of the all-models limit
                ai.antigem.data.agent.claude.ClaudeQuotaGroups.scopedLimits(rl).forEach {
                    Spacer(Modifier.height(8.dp))
                    UsageBar(stringResource(R.string.claude_settings_screen_weekly_limit_scoped, it.name), it.used, formatReset(it.resetsAt))
                }
            }
        }
    }

    if (showLogin) ClaudeLoginDialog(deps.account) { showLogin = false }
}

// ======================================================================== Chat defaults

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DefaultsPage(deps: ClaudeSettingsDeps) {
    val settings by deps.config.settings.collectAsState()
    val models by deps.backend.modelInfos.collectAsState()
    val controlsFlow = remember(deps.backend, deps.config) { deps.backend.observeDefaultChatOptions(deps.config) }
    val controls by controlsFlow.collectAsState(initial = emptyList())
    LaunchedEffect(Unit) {
        deps.config.loadSettings()
        if (models.isEmpty()) deps.backend.refreshInfo(force = false)
    }
    val model = (settings?.get("model") as? JsonPrimitive)?.content ?: "default"
    val mode = deps.config.defaultMode().orEmpty()

    ai.antigem.ui.components.AgentCapabilitySettings(controls) { id, choice ->
        deps.backend.selectDefaultChatOption(deps.config, id, choice)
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
        SectionTitle(stringResource(R.string.claude_settings_screen_default_permission_mode))
        AgentModeSetting(permissionModes, mode,
            { permissionModeLabel(it) }, { permissionModeDescription(it) }, { deps.config.setDefaultMode(it) })
    }


}

// ======================================================================== Permission rules

@Composable
private fun PermissionsPage(deps: ClaudeSettingsDeps) {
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
        ai.antigem.ui.designsystem.DsSettingsGroup(1) {
            DsSettingsRow(
                title = "本地终端沙箱",
                subtitle = "默认关闭（避免 PRoot/Termux 下 bubblewrap 报错）；开启后允许本地 Claude 使用原生沙盒，新建或重连会话生效",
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
    if (AuthPreferences.currentRemoteMode || localSandboxEnabled) {
        // The bridge reports prerequisite evidence, not a guarantee of effective isolation.
        val sandbox by deps.config.sandbox.collectAsState()
        LaunchedEffect(Unit) { deps.config.loadSandbox() }
        SettingsContentCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    SectionTitle(stringResource(R.string.claude_settings_screen_sandbox_commands))
                    Hint(
                        when {
                            sandbox == null -> stringResource(R.string.claude_settings_screen_checking_whether_the_sandbox_can_run_on)
                            sandbox?.available == true -> stringResource(R.string.claude_settings_screen_run_claude_s_shell_commands_in_an)
                            else -> stringResource(R.string.claude_settings_screen_not_available_here_auto_mode_already_asks, (sandbox?.reason ?: "原因未知").toString())
                        }
                    )
                }
                DsSwitch(
                    checked = sandbox?.enabled == true,
                    enabled = settings != null && (sandbox?.available == true || sandbox?.enabled == true),
                    onCheckedChange = { deps.config.setSandboxEnabled(it) }
                )
            }
        }
    }

    var addRuleExpanded by remember { mutableStateOf(false) }
    var expandedRuleGroups by remember { mutableStateOf(setOf<String>()) }
    ai.antigem.ui.designsystem.DsSettingsGroup(1) {
        DsSettingsRow(title = stringResource(R.string.claude_settings_screen_add_a_rule), icon = DsRoundedIcons.Add,
            showChevron = true, onClick = { addRuleExpanded = !addRuleExpanded })
    }
    DsExpandableContent(expanded = addRuleExpanded) {
    SettingsContentCard {
        Hint(stringResource(R.string.claude_settings_screen_rules_use_the_cli_syntax_bash_npm))
        Spacer(Modifier.height(6.dp))
        DsTextField(
            value = newRule,
            onValueChange = { newRule = it },
            placeholder = stringResource(R.string.claude_settings_screen_bash_npm_run_test),
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(6.dp))
        ai.antigem.ui.settings.SettingsSegments(listOf("allow" to "允许", "ask" to "询问", "deny" to "拒绝"), behavior, { behavior = it })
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
    val ruleGroups = listOf("allow" to "允许规则", "ask" to "询问规则", "deny" to "拒绝规则")
    ai.antigem.ui.designsystem.DsSettingsGroup(ruleGroups.size) { i ->
        val (b, title) = ruleGroups[i]
        val rules = deps.config.rules(b)
        Column {
            DsSettingsRow(title = title, icon = DsRoundedIcons.Security,
                trailingText = "${rules.size} 条", showChevron = true,
                onClick = { expandedRuleGroups = if (b in expandedRuleGroups) expandedRuleGroups - b else expandedRuleGroups + b })
            DsExpandableContent(expanded = b in expandedRuleGroups) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
            if (rules.isEmpty()) Hint(stringResource(R.string.claude_settings_screen_no_rules))
            rules.forEach { rule ->
                Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(rule, style = AntiGemDesign.typography.codeInline, modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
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

// ======================================================================== MCP servers

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun McpPage(deps: ClaudeSettingsDeps, conversation: ai.antigem.domain.model.Conversation?) {
    val cachedServers by deps.config.mcpServers.collectAsState()
    val cachedLoading by deps.config.mcpLoading.collectAsState()
    val cachedOps by deps.config.mcpOps.collectAsState()
    val cachedAddError by deps.config.mcpAddError.collectAsState()
    val cachedMcpError by deps.config.mcpError.collectAsState()
    val loadedTarget by deps.config.mcpTarget.collectAsState()
    val context = LocalContext.current
    val remote = ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint()
    val runtimeId = conversation?.id?.let(deps.backend::nativeRuntimeId)
    if (!remote && conversation?.id?.let(deps.backend::requiresNativeAccount) == true && runtimeId == null) {
        Hint("Claude 会话所属运行环境尚未读取。")
        return
    }
    val targetRuntimeId = if (remote) null else runtimeId ?: ai.antigem.data.local.RuntimeEnvironments.current(context).id
    val cwd = if (conversation == null) activeProjectPath() else conversation.workingDirectory?.takeIf { it.isNotBlank() }
        ?: conversation.workspaceUri?.removePrefix("file://")?.takeIf { it.isNotBlank() }
    val target = deps.config.mcpTargetKey(cwd, targetRuntimeId)
    val current = loadedTarget == target
    val servers = if (current) cachedServers else emptyList()
    val loading = !current || cachedLoading
    val ops = if (current) cachedOps else emptyMap()
    val addError = cachedAddError.takeIf { current }
    val mcpError = cachedMcpError.takeIf { current }
    var addDraft by remember(target) { mutableStateOf<ClaudeMcpAddRequest?>(null) }
    var toDelete by remember(target) { mutableStateOf<ai.antigem.data.agent.claude.ClaudeMcpServer?>(null) }
    var expandedTools by remember(target) { mutableStateOf(setOf<String>()) }
    var expandedErrors by remember(target) { mutableStateOf(setOf<String>()) }
    val pluginManager = remember(context) { AgyNativePluginManager(context) }
    var officialLogos by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    LaunchedEffect(pluginManager) {
        officialLogos = runCatching { pluginManager.loadOfficialLogoMap() }.getOrDefault(emptyMap())
    }
    LaunchedEffect(target) { deps.config.loadMcp(cwd, targetRuntimeId) }

    Hint(listOfNotNull(targetRuntimeId ?: "远程 CLI", cwd ?: "默认工作区").joinToString(" · "))
    AgentMcpHeader(servers.size) { addDraft = ClaudeMcpAddRequest(name = "") }
    // quick presets, like the Antigravity MCP screen
    val deviceId = remember(context) {
        runCatching { android.provider.Settings.Secure.getString(context.contentResolver, android.provider.Settings.Secure.ANDROID_ID) }.getOrNull().orEmpty()
    }
    val bridge = ai.antigem.data.remote.AndroidLocalBridgeServer
    val deviceHeaders = if (deviceId.isNotBlank()) mapOf("X-Device-Id" to deviceId) else emptyMap()
    fun local(name: String, path: String) =
        ClaudeMcpAddRequest(name = name, transport = "http", url = "http://127.0.0.1:${bridge.DEFAULT_PORT}$path", headers = deviceHeaders)
    val presets = listOf(
        ClaudeMcpPreset("终端", "在终端里执行命令", DsRoundedIcons.Terminal, local("terminal_mcp", "/terminal")),
        ClaudeMcpPreset("Android", "点按、输入并读取这台手机", DsRoundedIcons.Device, local(bridge.ANDROID_AUTOMATION_MCP_NAME, "/android")),
        ClaudeMcpPreset("主题", "创建并切换应用主题", DsRoundedIcons.Theme, local(bridge.THEME_MCP_NAME, "/theme")),
        ClaudeMcpPreset("Stitch", "Google Stitch UI 设计 · API 密钥", DsRoundedIcons.Palette,
            ClaudeMcpAddRequest(name = "stitch", transport = "http", url = "https://stitch.googleapis.com/mcp", headers = mapOf("X-Goog-Api-Key" to "")))
    )
    // servers being added show up right away with their progress
    ops.filterKeys { name -> servers.none { it.name == name } }.forEach { (name, op) ->
        SettingsContentCard {
            Text(name, style = AntiGemDesign.typography.rowTitle)
            DsLoadingRow(label = if (op == "正在连接…" || op.startsWith("Connecting"))
                stringResource(R.string.claude_settings_screen_added_checking_that_it_starts_and_listing) else op)
        }
    }

    if (!loading && mcpError != null) {
        DsHintBanner(text = mcpError, tone = DsStatusTone.DANGER)
    }

    when {
        servers.isEmpty() && loading && ops.isEmpty() -> SettingsContentCard {
            DsLoadingRow(stringResource(R.string.claude_settings_screen_checking_mcp_servers))
        }
        servers.isEmpty() && ops.isEmpty() && mcpError == null -> SettingsContentCard {
            DsEmptyState(
                icon = DsRoundedIcons.Mcp,
                title = stringResource(R.string.claude_settings_screen_no_mcp_servers_yet),
                subtitle = null
            )
        }
    }

    servers.forEach { srv ->
        val op = ops[srv.name]
        val (statusColor, statusLabel) = when {
            op != null -> MaterialTheme.colorScheme.onSurfaceVariant to op
            srv.status == "connected" -> QuotaGreen to "已连接"
            srv.status == "pending" -> QuotaAmber to "启动中"
            srv.status == "failed" -> QuotaRed to "失败"
            srv.status == "needs-auth" -> QuotaAmber to "需要登录"
            srv.status == "disabled" -> MaterialTheme.colorScheme.onSurfaceVariant to "已停用"
            else -> MaterialTheme.colorScheme.onSurfaceVariant to srv.status.ifBlank { "未知" }.replaceFirstChar { it.uppercase() }
        }
        val cfg = srv.config
        fun cfgStr(key: String) = (cfg?.get(key) as? JsonPrimitive)?.content
        val transport = cfgStr("type") ?: if (cfgStr("url") != null) "http" else "stdio"
        val target = cfgStr("url") ?: listOfNotNull(cfgStr("command"),
            (cfg?.get("args") as? kotlinx.serialization.json.JsonArray)?.joinToString(" ") { (it as? JsonPrimitive)?.content.orEmpty() }).joinToString(" ").trim()
        val serverLogoUrl = remember(srv.name, target, officialLogos) {
            CatalogLogoResolver.resolve(
                name = srv.name,
                officialLogos = officialLogos,
                extraUrl = cfgStr("url")
            )
        }
        DsGroupedCard {
            DsSettingsRow(
                title = srv.name,
                leading = {
                    AgyPluginLogo(
                        displayName = srv.name,
                        logoUrl = serverLogoUrl,
                        fallbackSeed = srv.name
                    )
                },
                subtitle = listOfNotNull(transport, statusLabel, (srv.scope ?: srv.source)?.let { scopeLabel(it) }).joinToString(" · "),
                trailing = { when {
                    op != null -> DsActivityIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    srv.scope in setOf("user", "project", "local") -> DsIconButton(
                        icon = DsRoundedIcons.Delete,
                        label = stringResource(R.string.browser_screen_remove),
                        tint = QuotaRed.copy(alpha = 0.8f),
                        onClick = { toDelete = srv }
                    )
                } }
            )
            if (target.isNotBlank() || !srv.error.isNullOrBlank() || srv.tools.isNotEmpty()) {
            Column(Modifier.padding(start = SettingsDesign.PageGutter, end = SettingsDesign.PageGutter, bottom = AntiGemDesign.spacing.sm)) {
            if (target.isNotBlank()) {
                Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(AntiGemDesign.radii.sm), color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)) {
                    Text(if (transport == "stdio") "> $target" else stringResource(R.string.claude_settings_screen_url, target.toString()), style = AntiGemDesign.typography.codeInline,
                        maxLines = 2, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp))
                }
            }
            srv.error?.takeIf { it.isNotBlank() }?.let { err ->
                val open = srv.name in expandedErrors
                Spacer(Modifier.height(8.dp))
                Surface(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(AntiGemDesign.radii.sm)).clickable { expandedErrors = if (open) expandedErrors - srv.name else expandedErrors + srv.name },
                    shape = RoundedCornerShape(AntiGemDesign.radii.sm), color = QuotaRed.copy(alpha = 0.08f)
                ) {
                    Text(err, style = AntiGemDesign.typography.rowSubtitle, color = QuotaRed, maxLines = if (open) Int.MAX_VALUE else 2, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp))
                }
            }
            if (srv.tools.isNotEmpty()) {
                val open = srv.name in expandedTools
                Spacer(Modifier.height(6.dp))
                DsDisclosureHeader(
                    title = stringResource(R.string.claude_settings_screen_tools, srv.tools.size.toString()),
                    expanded = open,
                    onToggle = { expandedTools = if (open) expandedTools - srv.name else expandedTools + srv.name },
                    compact = true
                )
                DsExpandableContent(expanded = open) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        srv.tools.forEach { tool ->
                            Surface(shape = RoundedCornerShape(AntiGemDesign.radii.xs), color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)) {
                                Text(tool.name, style = AntiGemDesign.typography.codeInline, modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp))
                            }
                        }
                    }
                }
            }
            }
            }
        }
    }

    AgentMcpPresets(presets.map { p ->
        val req = p.request
        val added = req != null && servers.any { it.name == req.name }
        val busy = req != null && req.name in ops
        AgentMcpPresetUi(p.name, p.subtitle, p.icon, added, !added && !busy) {
            if (req != null) addDraft = req
        }
    })

    addDraft?.let { draft ->
        AddMcpDialog(
            initial = draft,
            cwd = cwd,
            error = addError?.takeIf { it.first == draft.name }?.second,
            onDismiss = { addDraft = null }
        ) { req ->
            deps.config.addMcp(req, cwd, targetRuntimeId)
            addDraft = null
        }
    }
    toDelete?.let { srv ->
        DsConfirmDialog(
            title = stringResource(R.string.claude_providers_page_remove, srv.name.toString()),
            message = stringResource(R.string.claude_settings_screen_claude_will_no_longer_be_able_to),
            confirmLabel = stringResource(R.string.browser_screen_remove),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onConfirm = {
                deps.config.removeMcp(srv.name, srv.scope, cwd, targetRuntimeId)
                toDelete = null
            },
            onDismiss = { toDelete = null }
        )
    }
}

private fun scopeLabel(scope: String) = when (scope) {
    "user" -> "所有项目"
    "local" -> "本项目（仅我）"
    "project" -> "本项目（.mcp.json）"
    else -> scope
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AddMcpDialog(
    initial: ClaudeMcpAddRequest,
    cwd: String?,
    error: String?,
    onDismiss: () -> Unit,
    onAdd: (ClaudeMcpAddRequest) -> Unit
) {
    var name by remember { mutableStateOf(initial.name) }
    var transport by remember { mutableStateOf(initial.transport) }
    var scope by remember { mutableStateOf(initial.scope) }
    var command by remember { mutableStateOf((listOf(initial.command) + initial.args).filter { it.isNotBlank() }.joinToString(" ")) }
    var url by remember { mutableStateOf(initial.url) }
    var pairs by remember {
        mutableStateOf(
            if (initial.transport == "stdio") initial.env.entries.joinToString("\n") { "${it.key}=${it.value}" }
            else initial.headers.entries.joinToString("\n") { "${it.key}: ${it.value}" }
        )
    }
    ai.antigem.ui.settings.SettingsEditor(
        title = if (initial.name.isBlank()) stringResource(R.string.claude_settings_screen_add_mcp_server) else stringResource(R.string.claude_providers_page_add, initial.name.toString()),
        canSave = name.isNotBlank() && (if (transport == "stdio") command.isNotBlank() else url.isNotBlank()),
        onBack = onDismiss,
        onSave = {
            val parts = command.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
            val sep = if (transport == "stdio") "=" else ":"
            val map = pairs.lines().mapNotNull { line ->
                val i = line.indexOf(sep)
                if (i <= 0) null else line.substring(0, i).trim() to line.substring(i + 1).trim()
            }.toMap()
            onAdd(
                ClaudeMcpAddRequest(
                    name = name, scope = scope, transport = transport,
                    command = parts.firstOrNull().orEmpty(), args = parts.drop(1),
                    env = if (transport == "stdio") map else emptyMap(),
                    url = url, headers = if (transport != "stdio") map else emptyMap(),
                    cwd = cwd.orEmpty()
                )
            )
        }
    ) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
            DsTextField(value = name, onValueChange = { name = it.trim() }, label = stringResource(R.string.browser_screen_name), modifier = Modifier.fillMaxWidth(), placeholder = "例如 filesystem 或 github", colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor()))
            Text(stringResource(R.string.claude_settings_screen_transport), style = AntiGemDesign.typography.rowTitle)
            ai.antigem.ui.settings.SettingsSegments(listOf("stdio" to "Stdio", "http" to "HTTP", "sse" to "SSE"), transport, { transport = it })
            Text(stringResource(R.string.claude_settings_screen_available_in), style = AntiGemDesign.typography.rowTitle)
            ai.antigem.ui.settings.SettingsSegments(
                listOf("user" to "所有项目", "local" to "本项目（仅我）", "project" to "本项目（.mcp.json）")
                    .filter { it.first == "user" || cwd != null }, scope, { scope = it })
            if (transport == "stdio") {
                DsTextField(
                    value = command,
                    onValueChange = { command = it },
                    label = stringResource(R.string.claude_settings_screen_command_and_arguments),
                    placeholder = "npx -y @modelcontextprotocol/server-filesystem /sdcard",
                    singleLine = false,
                    modifier = Modifier.fillMaxWidth()
                )
                DsTextField(
                    value = pairs,
                    onValueChange = { pairs = it },
                    label = stringResource(R.string.claude_settings_screen_environment_key_value_per_line),
                    singleLine = false,
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = "API_KEY=your_value",
                    colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor())
                )
            } else {
                DsTextField(
                    value = url,
                    onValueChange = { url = it.trim() },
                    label = "URL",
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = "https://example.com/mcp",
                    colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor())
                )
                DsTextField(
                    value = pairs,
                    onValueChange = { pairs = it },
                    label = stringResource(R.string.claude_settings_screen_headers_name_value_per_line),
                    singleLine = false,
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = "Authorization: Bearer ...",
                    colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor())
                )
            }
        }
    }
}

// ======================================================================== Plugins

@Composable
private fun PluginsPage(deps: ClaudeSettingsDeps) {
    val data by deps.config.plugins.collectAsState()
    val pluginsError by deps.config.pluginsError.collectAsState()
    val ops by deps.config.pluginOps.collectAsState()
    var tab by remember { mutableIntStateOf(0) }
    var query by remember { mutableStateOf("") }
    var marketSource by remember { mutableStateOf("") }
    var addingMarket by remember { mutableStateOf<String?>(null) }
    // Marketplaces tab: the marketplace whose plugins are shown under it, and the filter of that list
    var expandedMarket by remember { mutableStateOf<String?>(null) }
    var marketQuery by remember { mutableStateOf("") }
    var namesBeforeAdd by remember { mutableStateOf<Set<String>>(emptySet()) }
    var scrollToMarket by remember { mutableStateOf<String?>(null) }
    // a repository Claude couldn't add as a marketplace: offer the "Set up with AI" request (the CLI's error is a toast)
    var aiSetup by remember { mutableStateOf<String?>(null) }
    var lastFailed by remember { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    val pluginManager = remember(context) { AgyNativePluginManager(context) }
    var officialLogos by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    LaunchedEffect(pluginManager) {
        officialLogos = runCatching { pluginManager.loadOfficialLogoMap() }.getOrDefault(emptyMap())
    }
    LaunchedEffect(Unit) { deps.config.loadPlugins() }
    // the field empties once the marketplace add has finished, and the marketplace just added opens with its
    // plugins (the list is reloaded before the action ends), so they can be installed right there
    LaunchedEffect(ops) {
        addingMarket?.let { src ->
            if (src !in ops) {
                val markets = data?.marketplaces.orEmpty()
                val added = markets.firstOrNull { it.name !in namesBeforeAdd } ?: markets.firstOrNull { sameMarketSource(it, src) }
                added?.let { expandedMarket = it.name; marketQuery = ""; scrollToMarket = it.name }
                if (added == null) { aiSetup = src; lastFailed = src } else lastFailed = null
                addingMarket = null
                marketSource = ""
            }
        }
    }

    // the catalog has thousands of plugins: search once typing pauses, off the main thread
    val available = data?.plugins?.available.orEmpty()
    val searchIndex = remember(available) {
        available.map { p ->
            val zhName = AgentCatalogText.name(p.name)
            val zhDesc = AgentCatalogText.description(p.description)
            val zhCat = p.category?.let { AgentCatalogText.category(it) }.orEmpty()
            "${p.name}\n$zhName\n${p.description}\n$zhDesc\n${p.category.orEmpty()}\n$zhCat".lowercase()
        }
    }
    var results by remember { mutableStateOf(available) }
    var searching by remember { mutableStateOf(false) }
    LaunchedEffect(query, available) {
        searching = true
        if (query.isNotBlank()) kotlinx.coroutines.delay(300)
        val q = query.trim().lowercase()
        results = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            if (q.isEmpty()) available else available.filterIndexed { i, _ -> searchIndex[i].contains(q) }
        }
        searching = false
    }

    Column(Modifier.fillMaxSize()) {
        ai.antigem.ui.designsystem.DsSlidingSelector(
            options = remember {
                listOf(
                    ai.antigem.ui.designsystem.DsSegmentOption(0, "已安装"),
                    ai.antigem.ui.designsystem.DsSegmentOption(1, "发现"),
                    ai.antigem.ui.designsystem.DsSegmentOption(2, "市场")
                )
            },
            selected = tab,
            onSelect = { tab = it },
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            equalWidth = true,
            contentPadding = PaddingValues(4.dp),
            itemSpacing = 2.dp,
            itemContentPadding = PaddingValues(horizontal = 8.dp, vertical = 9.dp),
            minItemHeight = 38.dp,
            textStyle = MaterialTheme.typography.labelMedium.copy(
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold
            )
        )
        val d = data
        if (d == null) {
            Box(Modifier.padding(SettingsDesign.PageGutter)) {
                if (pluginsError != null) {
                    DsHintBanner(text = pluginsError.orEmpty(), tone = DsStatusTone.DANGER)
                } else {
                    DsLoadingRow(stringResource(R.string.claude_settings_screen_loading_plugins_the_catalog_can_take_a))
                }
            }
            return@Column
        }
        val installedIds = remember(d) { d.plugins.installed.map { it.key }.toSet() }
        // every marketplace's plugins (ids are name@marketplace), the installed ones included
        val byMarket = remember(d) {
            val availableIds = d.plugins.available.map { it.key }.toSet()
            (d.plugins.available + d.plugins.installed.filter { it.key !in availableIds })
                .groupBy { it.key.substringAfter('@', "") }
                .mapValues { (_, list) -> list.sortedBy { it.name.lowercase() } }
        }
        val listState = androidx.compose.foundation.lazy.rememberLazyListState()
        val bounce = ai.antigem.ui.components.rememberBouncyLazyScroll(listState)
        LaunchedEffect(scrollToMarket, d) {
            val name = scrollToMarket ?: return@LaunchedEffect
            val i = d.marketplaces.indexOfFirst { it.name == name }
            // the Marketplaces tab lists "about" and "add" first; only the opened marketplace has rows under it
            if (tab == 2 && i >= 0) listState.animateScrollToItem(2 + i)
            scrollToMarket = null
        }
        androidx.compose.foundation.lazy.LazyColumn(
            Modifier.fillMaxSize().then(bounce.modifier),
            state = listState,
            contentPadding = androidx.compose.foundation.layout.PaddingValues(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 16.dp + WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            userScrollEnabled = bounce.userScrollEnabled,
            overscrollEffect = bounce.overscrollEffect
        ) {
            when (tab) {
                0 -> {
                    if (d.plugins.installed.isEmpty()) item { Hint(stringResource(R.string.claude_settings_screen_no_plugins_installed_find_some_in_discover)) }
                    items(d.plugins.installed.size, key = { "i_${d.plugins.installed[it].key}_${d.plugins.installed[it].scope}_$it" }) { i ->
                        val p = d.plugins.installed[i]
                        val op = ops[p.key]
                        val rawName = p.name.ifBlank { p.key }
                        val displayName = AgentCatalogText.name(rawName)
                        val marketLabel = p.key.substringAfter('@', "").takeIf { it.isNotBlank() }?.let { AgentCatalogText.name(it) }
                        val logoUrl = remember(p.key, rawName, officialLogos) {
                            CatalogLogoResolver.resolve(name = rawName, officialLogos = officialLogos, extraCandidates = listOf(p.key))
                        }
                        SettingsContentCard {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                AgyPluginLogo(displayName = displayName, logoUrl = logoUrl, fallbackSeed = p.key)
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(displayName, style = AntiGemDesign.typography.rowTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    val sub = listOfNotNull(
                                        p.version?.let { "v$it" },
                                        p.scope?.let { scopeLabel(it) },
                                        marketLabel
                                    ).joinToString(" · ")
                                    if (sub.isNotBlank()) Text(
                                        text = sub,
                                        style = AntiGemDesign.typography.rowSubtitle,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                val pEnabled = p.enabled
                                if (op != null) PluginProgress(op)
                                else if (pEnabled != null) DsSwitch(
                                    checked = pEnabled,
                                    onCheckedChange = { deps.config.pluginAction(if (it) "enable" else "disable", ClaudePluginAction(plugin = p.key, scope = p.scope)) }
                                )
                            }
                            if (p.description.isNotBlank()) {
                                Spacer(Modifier.height(8.dp))
                                Text(
                                    text = AgentCatalogText.description(p.description),
                                    style = AntiGemDesign.typography.rowSubtitle,
                                    maxLines = 3,
                                    overflow = TextOverflow.Ellipsis,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                            ) {
                                DsButton(
                                    text = stringResource(R.string.claude_settings_screen_update),
                                    onClick = { deps.config.pluginAction("update", ClaudePluginAction(plugin = p.key)) },
                                    kind = DsButtonKind.SECONDARY,
                                    minHeight = 36.dp,
                                    modifier = Modifier.weight(1f),
                                    enabled = op == null
                                )
                                DsButton(
                                    text = stringResource(R.string.claude_settings_screen_uninstall),
                                    onClick = { deps.config.pluginAction("uninstall", ClaudePluginAction(plugin = p.key, scope = p.scope)) },
                                    kind = DsButtonKind.SECONDARY,
                                    minHeight = 36.dp,
                                    modifier = Modifier.weight(1f),
                                    enabled = op == null,
                                    contentColor = QuotaRed
                                )
                            }
                        }
                    }
                }
                1 -> {
                    item(key = "search") {
                        DsSearchField(
                            value = query,
                            onValueChange = { query = it },
                            placeholder = stringResource(R.string.claude_settings_screen_search_plugins, available.size.toString()),
                            clearDescription = stringResource(R.string.accounts_ui_close),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    item(key = "count") { Hint(if (searching) stringResource(R.string.claude_settings_screen_searching) else stringResource(R.string.claude_settings_screen_plugin_s, results.size.toString())) }
                    items(results.size, key = { "a_" + results[it].key }) { i ->
                        val p = results[i]
                        val op = ops[p.key]
                        val displayName = AgentCatalogText.name(p.name)
                        val marketLabel = p.key.substringAfter('@', "").takeIf { it.isNotBlank() }?.let { AgentCatalogText.name(it) }
                        val logoUrl = remember(p.key, p.name, officialLogos) {
                            CatalogLogoResolver.resolve(name = p.name, officialLogos = officialLogos, extraCandidates = listOf(p.key))
                        }
                        SettingsContentCard {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                AgyPluginLogo(displayName = displayName, logoUrl = logoUrl, fallbackSeed = p.key)
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(displayName, style = AntiGemDesign.typography.rowTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    val sub = listOfNotNull(
                                        p.category?.let { AgentCatalogText.category(it) },
                                        marketLabel
                                    ).joinToString(" · ")
                                    if (sub.isNotBlank()) Text(
                                        text = sub,
                                        style = AntiGemDesign.typography.rowSubtitle,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                when {
                                    op != null -> PluginProgress(op)
                                    p.key in installedIds -> DsStatusPill(label = stringResource(R.string.claude_settings_screen_installed), tone = DsStatusTone.SUCCESS)
                                    else -> DsButton(
                                        text = stringResource(R.string.claude_settings_screen_install),
                                        onClick = { deps.config.pluginAction("install", ClaudePluginAction(plugin = p.key, scope = "user")) },
                                        kind = DsButtonKind.PRIMARY
                                    )
                                }
                            }
                            if (p.description.isNotBlank()) {
                                Spacer(Modifier.height(8.dp))
                                Text(
                                    text = AgentCatalogText.description(p.description),
                                    style = AntiGemDesign.typography.rowSubtitle,
                                    maxLines = 3,
                                    overflow = TextOverflow.Ellipsis,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
                else -> {
                    item(key = "add") {
                        SettingsContentCard {
                            SectionTitle(stringResource(R.string.claude_settings_screen_add_a_marketplace))
                            Hint(stringResource(R.string.claude_settings_screen_github_owner_repo_a_git_url_or))
                            lastFailed?.let { failed ->
                                ai.antigem.ui.settings.SetupWithAiLink(AppColors.primary) { aiSetup = failed }
                            }
                            Spacer(Modifier.height(6.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                DsTextField(value = marketSource, onValueChange = { marketSource = it.trim() }, placeholder = "owner/repo", modifier = Modifier.weight(1f))
                                Spacer(Modifier.width(8.dp))
                                val adding = addingMarket != null
                                DsButton(
                                    text = stringResource(R.string.browser_screen_add),
                                    kind = DsButtonKind.PRIMARY,
                                    enabled = marketSource.isNotBlank() && !adding,
                                    loading = adding,
                                    onClick = {
                                        namesBeforeAdd = d.marketplaces.map { it.name }.toSet()
                                        addingMarket = marketSource
                                        deps.config.pluginAction("marketplace-add", ClaudePluginAction(source = marketSource))
                                    }
                                )
                            }
                        }
                    }
                    d.marketplaces.forEach { m ->
                        val plugins = byMarket[m.name].orEmpty()
                        val open = expandedMarket == m.name
                        item(key = "m_" + m.name) {
                            val op = ops[m.name]
                            SettingsContentCard {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Row(
                                        Modifier.weight(1f).clickable { expandedMarket = if (open) null else m.name; marketQuery = "" },
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                            Text(AgentCatalogText.name(m.name), style = AntiGemDesign.typography.rowTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            Text(
                                                text = listOfNotNull("${plugins.size} 个插件", listOfNotNull(m.repo, m.url, m.source).firstOrNull()).joinToString(" · "),
                                                style = AntiGemDesign.typography.rowSubtitle,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                        Icon(if (open) DsRoundedIcons.Up else DsRoundedIcons.Down, if (open) stringResource(R.string.claude_settings_screen_hide_plugins) else stringResource(R.string.claude_settings_screen_show_plugins))
                                    }
                                    if (op != null) PluginProgress(op)
                                    else {
                                        DsIconButton(
                                            icon = DsRoundedIcons.Refresh,
                                            label = stringResource(R.string.claude_settings_screen_refresh_catalog),
                                            onClick = { deps.config.pluginAction("marketplace-update", ClaudePluginAction(name = m.name)) }
                                        )
                                        DsIconButton(
                                            icon = DsRoundedIcons.Delete,
                                            label = stringResource(R.string.browser_screen_remove),
                                            tint = QuotaRed.copy(alpha = 0.8f),
                                            onClick = { deps.config.pluginAction("marketplace-remove", ClaudePluginAction(name = m.name)) }
                                        )
                                    }
                                }
                            }
                        }
                        if (open) {
                            // its plugins, to install right here (the same as from Discover)
                            if (plugins.size > 8) item(key = "mq_" + m.name) {
                                DsSearchField(
                                    value = marketQuery,
                                    onValueChange = { marketQuery = it },
                                    placeholder = stringResource(R.string.claude_settings_screen_search_plugins_in, plugins.size.toString(), m.name.toString()),
                                    clearDescription = stringResource(R.string.accounts_ui_close),
                                    modifier = Modifier.fillMaxWidth().padding(start = 12.dp)
                                )
                            }
                            val q = marketQuery.trim().lowercase()
                            val shown = if (q.isEmpty()) plugins else plugins.filter {
                                "${it.name}\n${AgentCatalogText.name(it.name)}\n${it.description}\n${AgentCatalogText.description(it.description)}\n${it.category.orEmpty()}\n${it.category?.let { c -> AgentCatalogText.category(c) }.orEmpty()}".lowercase().contains(q)
                            }
                            if (plugins.isEmpty()) item(key = "me_" + m.name) {
                                Box(Modifier.padding(start = 12.dp)) { Hint(stringResource(R.string.claude_settings_screen_no_plugins_in_this_marketplace_yet_refresh)) }
                            }
                            items(shown.size, key = { "mp_" + m.name + "_" + shown[it].key }) { j ->
                                val p = shown[j]
                                val pop = ops[p.key]
                                val displayName = AgentCatalogText.name(p.name)
                                val logoUrl = remember(p.key, p.name, officialLogos) {
                                    CatalogLogoResolver.resolve(name = p.name, officialLogos = officialLogos, extraCandidates = listOf(p.key))
                                }
                                SettingsContentCard(Modifier.padding(start = 12.dp)) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                                    ) {
                                        AgyPluginLogo(displayName = displayName, logoUrl = logoUrl, fallbackSeed = p.key)
                                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                            Text(displayName, style = AntiGemDesign.typography.rowTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            p.category?.let {
                                                Text(
                                                    text = AgentCatalogText.category(it),
                                                    style = AntiGemDesign.typography.rowSubtitle,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                        }
                                        when {
                                            pop != null -> PluginProgress(pop)
                                            p.key in installedIds -> DsStatusPill(label = stringResource(R.string.claude_settings_screen_installed), tone = DsStatusTone.SUCCESS)
                                            else -> DsButton(
                                                text = stringResource(R.string.claude_settings_screen_install),
                                                onClick = { deps.config.pluginAction("install", ClaudePluginAction(plugin = p.key, scope = "user")) },
                                                kind = DsButtonKind.PRIMARY
                                            )
                                        }
                                    }
                                    if (p.description.isNotBlank()) {
                                        Spacer(Modifier.height(8.dp))
                                        Text(
                                            text = AgentCatalogText.description(p.description),
                                            style = AntiGemDesign.typography.rowSubtitle,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    aiSetup?.let { src ->
        ai.antigem.ui.settings.SetupWithAiDialog(src, ai.antigem.domain.model.AgentKind.CLAUDE, "Claude Code 在里面没找到插件市场") { aiSetup = null }
    }
}

/** Whether marketplace [m] is the one added from [source] (owner/repo, a GitHub URL or a git URL). */
private fun sameMarketSource(m: ai.antigem.data.agent.claude.ClaudeMarketplace, source: String): Boolean {
    fun norm(x: String) = x.trim().trimEnd('/').removeSuffix(".git").lowercase()
        .removePrefix("https://").removePrefix("http://").removePrefix("www.").removePrefix("github.com/")
    val src = norm(source)
    if (src.isEmpty()) return false
    return listOfNotNull(m.repo, m.url, m.source).map(::norm).any { it == src || it.endsWith("/$src") || src.endsWith("/$it") }
}

/** The running (or queued) action of one plugin / marketplace. */
@Composable
private fun PluginProgress(action: String) {
    DsLoadingRow(
        when (action) {
                "install" -> stringResource(R.string.claude_settings_screen_installing)
                "uninstall" -> stringResource(R.string.claude_settings_screen_removing)
                "enable" -> stringResource(R.string.claude_settings_screen_enabling)
                "disable" -> stringResource(R.string.claude_settings_screen_disabling)
                "update", "marketplace-update" -> stringResource(R.string.claude_settings_screen_updating)
                "marketplace-remove" -> stringResource(R.string.claude_settings_screen_removing)
                else -> stringResource(R.string.claude_settings_screen_working)
            }
    )
}

// ======================================================================== Memory

@Composable
private fun MemoryPage(deps: ClaudeSettingsDeps) {
    val memory by deps.config.memory.collectAsState()
    val memoryError by deps.config.memoryError.collectAsState()
    val auto by deps.config.autoMemory.collectAsState()
    val settings by deps.config.settings.collectAsState()
    val settingsError by deps.config.settingsError.collectAsState()
    // the project Claude chats run in: the open project, otherwise the bridge's default workspace
    val cwd = activeProjectPath()
    val projectName = cwd?.trimEnd('/')?.substringAfterLast('/')?.ifBlank { null } ?: "默认工作区"
    var scope by remember { mutableStateOf("user") }
    var text by remember { mutableStateOf("") }
    var openNote by remember { mutableStateOf<String?>(null) }
    var noteToDelete by remember { mutableStateOf<String?>(null) }
    var noteToShare by remember(cwd) { mutableStateOf<Triple<String, ai.antigem.data.agent.claude.ClaudeAutoMemoryFile, String>?>(null) }
    val storageScope = remember(cwd, auto) { ai.antigem.data.memory.MemoryBridgeClient.storageScope() }
    LaunchedEffect(cwd) { deps.config.loadMemory(scope, if (scope == "project") cwd else null) }
    LaunchedEffect(memory) { memory?.let { text = it.content } }
    LaunchedEffect(cwd) { deps.config.loadAutoMemory(cwd); deps.config.loadSettings() }

    SettingsContentCard {
        SectionTitle("自动记忆配置")
        val native = settings
        val raw = native?.get("autoMemoryEnabled")
        val selected = when (raw) {
            null -> "inherit"
            JsonPrimitive(true) -> "true"
            JsonPrimitive(false) -> "false"
            else -> null
        }
        when {
            native == null -> if (settingsError != null) DsHintBanner(text = settingsError.orEmpty(), tone = DsStatusTone.DANGER)
                else DsLoadingRow("正在读取 Claude 配置…")
            selected == null -> Hint("原生字段格式未知，请在 CLI 配置中检查。")
            else -> ai.antigem.ui.settings.SettingsSegments(
                listOf("inherit" to "继承默认", "true" to "启用", "false" to "停用"),
                selected, { next -> deps.config.setValue("autoMemoryEnabled",
                    if (next == "inherit") null else JsonPrimitive(next == "true")) })
        }
        (native?.get("autoMemoryDirectory") as? JsonPrimitive)?.takeIf { it.isString }?.let {
            Hint("自定义记忆目录：${it.content}。目录管理以 CLI 为准。")
        }
    }

    // ---- auto memory
    SettingsContentCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                SectionTitle(stringResource(R.string.claude_settings_screen_claude_s_memory, projectName.toString()))
            }
        }
        val a = auto
        when {
            a == null -> DsLoadingRow(stringResource(R.string.bridge_ui_checking))
            a.error != null -> DsHintBanner(text = a.error.orEmpty(), tone = DsStatusTone.DANGER)
            a.files.isEmpty() -> Hint(stringResource(R.string.claude_settings_screen_no_notes_yet_ask_claude_to_remember))
            else -> {
                AgentCliPath(a.dir, title = "记忆目录")
                a.files.forEach { f ->
                    val open = openNote == f.name
                    DsHairlineDivider(Modifier.padding(vertical = 6.dp))
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(AntiGemDesign.radii.xs)).clickable { openNote = if (open) null else f.name },
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(f.name, style = AntiGemDesign.typography.codeInline)
                            Hint(java.text.SimpleDateFormat("d MMM yyyy, HH:mm", java.util.Locale.getDefault()).format(java.util.Date(f.modified)))
                        }
                        DsIconButton(
                            icon = DsRoundedIcons.Delete,
                            label = stringResource(R.string.browser_screen_delete),
                            tint = QuotaRed.copy(alpha = 0.8f),
                            onClick = { noteToDelete = f.name }
                        )
                    }
                    if (open) {
                        Surface(shape = RoundedCornerShape(AntiGemDesign.radii.sm), color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.05f), modifier = Modifier.fillMaxWidth()) {
                            Text(f.content, style = AntiGemDesign.typography.codeBlock, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.padding(AntiGemDesign.spacing.sm))
                        }
                        if (cwd != null && cwd.startsWith("/") && cwd != "/" && f.content.isNotBlank() &&
                            !ai.antigem.data.preferences.AuthPreferences.currentRemoteMode) {
                            DsButton(
                                text = "复制到公共项目记忆",
                                kind = DsButtonKind.TEXT,
                                onClick = { noteToShare = Triple(a.dir, f, storageScope) }
                            )
                        }
                    }
                }
            }
        }
    }

    // ---- CLAUDE.md
    SettingsContentCard {
        SectionTitle(stringResource(R.string.claude_settings_screen_instructions_claude_md))
        Spacer(Modifier.height(8.dp))
        ai.antigem.ui.settings.SettingsSegments(
            listOf("user" to stringResource(R.string.claude_settings_screen_all_projects), "project" to projectName),
            scope, { next ->
                if (next != scope) {
                    text = ""
                    deps.config.loadMemory(next, if (next == "project") cwd else null)
                    scope = next
                }
            })
        Spacer(Modifier.height(8.dp))
        val m = memory
        if (m == null) {
            if (memoryError != null) {
                DsHintBanner(text = memoryError.orEmpty(), tone = DsStatusTone.DANGER)
            } else {
                DsLoadingRow(stringResource(R.string.bridge_ui_checking))
            }
        } else {
            Hint(
                (if (scope == "user") "所有项目都在用 · " else "只在 $projectName 里用 · ") +
                    m.path + if (!m.exists) "（保存时创建）" else ""
            )
            Spacer(Modifier.height(6.dp))
            DsTextField(
                value = text,
                onValueChange = { text = it },
                placeholder = stringResource(R.string.claude_settings_screen_instructions_claude_follows_in_every_chat_prefer),
                singleLine = false,
                minLines = 8,
                modifier = Modifier.fillMaxWidth().heightIn(min = 220.dp)
            )
            Spacer(Modifier.height(8.dp))
            DsButton(
                text = stringResource(R.string.claude_providers_page_save),
                onClick = { deps.config.saveMemory(scope, if (scope == "project") cwd else null, text) },
                kind = DsButtonKind.PRIMARY,
                enabled = text != m.content
            )
        }
    }

    noteToShare?.let { (sourceDir, note, capturedScope) ->
        val origin = remember(sourceDir, note) {
            ai.antigem.data.memory.NativeMemoryOrigin.capture(
                "claude", "auto-memory", sourceDir + "/" + note.name, note.content, note.content)
        }
        val review = ai.antigem.ui.settings.rememberNativeMemoryReview(origin, cwd, note.content, capturedScope)
        DsConfirmDialog(
            title = "共享原生记忆",
            message = "将 ${note.name} 复制为当前项目的公共记忆，保留 Claude 原文。不自动发送给其他 Agent。",
            confirmLabel = "复制",
            dismissLabel = "取消",
            confirmEnabled = review.ready && cwd != null,
            onConfirm = {
                val project = cwd
                if (project != null) deps.config.shareAutoMemory(project, sourceDir, note, capturedScope)
                noteToShare = null
            },
            onDismiss = { noteToShare = null },
            content = { ai.antigem.ui.settings.NativeMemoryReviewContent(review) }
        )
    }

    noteToDelete?.let { name ->
        DsConfirmDialog(
            title = stringResource(R.string.claude_settings_screen_delete, name.toString()),
            message = stringResource(R.string.claude_settings_screen_claude_forgets_what_this_note_says),
            confirmLabel = stringResource(R.string.browser_screen_delete),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onConfirm = {
                deps.config.deleteAutoMemory(cwd, name)
                noteToDelete = null
            },
            onDismiss = { noteToDelete = null }
        )
    }
}

// ======================================================================== Advanced

@Composable
private fun AdvancedPage(deps: ClaudeSettingsDeps) {
    val settings by deps.config.settings.collectAsState()
    val path by deps.config.settingsPath.collectAsState()
    val error by deps.config.settingsError.collectAsState()
    var text by remember { mutableStateOf("") }
    var parseError by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { deps.config.loadSettings() }
    LaunchedEffect(settings) { settings?.let { text = prettyJson.encodeToString(JsonObject.serializer(), it) } }

    AgentCliPath(path, title = "配置文件路径")
    val snapshot = settings
    if (snapshot != null) {
        val env = snapshot["env"]
        val current = (env as? JsonObject)?.get("USE_BUILTIN_RIPGREP")
        val supported = (env == null || env is JsonObject) &&
            (current == null || current == JsonPrimitive("0") || current == JsonPrimitive("1"))
        val clean = text == prettyJson.encodeToString(JsonObject.serializer(), snapshot)
        SettingsContentCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    SectionTitle(stringResource(R.string.claude_system_ripgrep))
                    Hint(stringResource(R.string.claude_system_ripgrep_detail))
                }
                DsSwitch(
                    checked = current == JsonPrimitive("0"),
                    enabled = supported && clean && error == null,
                    onCheckedChange = { deps.config.setSystemRipgrep(snapshot, it) }
                )
            }
            if (!supported) Hint(stringResource(R.string.claude_system_ripgrep_custom))
            else if (!clean) Hint(stringResource(R.string.claude_system_ripgrep_unsaved))
        }
    }
    error?.let { Text(it, color = QuotaRed, style = AntiGemDesign.typography.rowSubtitle) }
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
    parseError?.let { Text(it, color = QuotaRed, style = AntiGemDesign.typography.rowSubtitle) }
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        DsButton(
            text = stringResource(R.string.browser_screen_reload),
            onClick = { deps.config.loadSettings() },
            kind = DsButtonKind.SECONDARY,
            modifier = Modifier.weight(1f)
        )
        DsButton(
            text = stringResource(R.string.claude_settings_screen_validate_save),
            kind = DsButtonKind.PRIMARY,
            modifier = Modifier.weight(1f),
            onClick = {
                val parsed: JsonElement? = runCatching { Json.parseToJsonElement(text) }.getOrElse {
                    parseError = "JSON 无效：${it.message}"
                    null
                }
                when (parsed) {
                    null -> Unit
                    is JsonObject -> deps.config.saveSettings(parsed, "settings.json 已保存")
                    else -> parseError = "settings.json 必须是 JSON 对象"
                }
            }
        )
    }
}

private data class ClaudeMcpPreset(
    val name: String,
    val subtitle: String,
    val icon: androidx.compose.ui.graphics.vector.ImageVector,
    val request: ClaudeMcpAddRequest?
)
