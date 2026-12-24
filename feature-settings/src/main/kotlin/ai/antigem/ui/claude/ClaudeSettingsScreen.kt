package ai.antigem.ui.claude

import ai.antigem.core.resources.R
import ai.antigem.data.agent.claude.ClaudeAccountManager
import ai.antigem.data.agent.claude.ClaudeSessionFacade
import ai.antigem.data.agent.claude.ClaudeConfigManager
import ai.antigem.data.agent.claude.ClaudePreferences
import ai.antigem.data.agent.claude.ClaudeStatus
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.ui.agents.agentStatusColor
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.SettingsRowItem
import ai.antigem.ui.designsystem.SettingsRowList
import ai.antigem.ui.settings.SettingsPageBody
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource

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
    val backend: ClaudeSessionFacade,
    val prefs: ClaudePreferences
)

/** Claude Code's own settings page: a list of rows, each opening one page (Settings → Claude Code). */
@Composable
fun ClaudeSettingsGroup(deps: ClaudeSettingsDeps, cardBg: Color, header: (@Composable () -> Unit)? = null, onOpen: (ClaudeSettingsPage) -> Unit) {
    val status by deps.account.status.collectAsStateWithLifecycle()
    val settings by deps.config.settings.collectAsStateWithLifecycle()
    val mcp by deps.config.mcpServers.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) {
        if (status == null) deps.account.refreshStatus()
        if (settings == null) deps.config.loadSettings()
    }
    val state by deps.account.state.collectAsStateWithLifecycle()
    val auth = status?.auth
    val accountBadge = when (state) {
        ClaudeStatus.READY -> auth?.subscriptionType?.let { ai.antigem.ui.agents.claudePlanLabel(it) } ?: "已登录"
        ClaudeStatus.SIGNED_OUT -> "未登录"
        else -> state.label
    }
    val accountColor = agentStatusColor(state)
    val providers by deps.backend.providers.collectAsStateWithLifecycle()
    val allowCount = settings?.let { deps.config.rules("allow").size } ?: 0
    @Composable
    fun row(page: ClaudeSettingsPage, icon: androidx.compose.ui.graphics.vector.ImageVector, value: String? = null, valueColor: Color? = null) =
        SettingsRowItem(icon, AppColors.primary, stringResource(page.titleRes), value, valueColor,
            leading = if (page == ClaudeSettingsPage.ACCOUNT) {
                @Composable {
                    val email = auth?.email?.takeIf { it.isNotBlank() }.orEmpty()
                    if (auth?.loggedIn == true && email.isNotBlank()) {
                        ai.antigem.ui.agents.AccountAvatar(
                            email = email,
                            displayName = email,
                            size = ai.antigem.ui.components.BrandLogoSizes.Settings,
                            showVerifiedBadge = state == ClaudeStatus.READY,
                        )
                    } else {
                        ai.antigem.ui.components.AgentBrandLogo(ai.antigem.domain.model.AgentKind.CLAUDE, size = ai.antigem.ui.components.BrandLogoSizes.Settings)
                    }
                }
            } else null
        ) { onOpen(page) }
    val claudeTone = when (state) {
        ClaudeStatus.READY -> ai.antigem.ui.designsystem.DsStatusTone.SUCCESS
        ClaudeStatus.SIGNING_IN, ClaudeStatus.CHECKING, ClaudeStatus.NOT_INSTALLED -> ai.antigem.ui.designsystem.DsStatusTone.WARNING
        ClaudeStatus.BRIDGE_OUTDATED, ClaudeStatus.ERROR -> ai.antigem.ui.designsystem.DsStatusTone.DANGER
        else -> ai.antigem.ui.designsystem.DsStatusTone.NEUTRAL
    }
    val claudeTitle = listOfNotNull(
        "Claude Code",
        auth?.email?.takeIf { it.isNotBlank() },
        auth?.subscriptionType?.takeIf { it.isNotBlank() }?.let { ai.antigem.ui.agents.claudePlanLabel(it) },
    ).joinToString(" · ")
    SettingsRowList(
        cardBg = cardBg,
        horizontalPadding = AgclioDesign.spacing.screenHorizontal,
        groupSpacing = AgclioDesign.spacing.xl,
        header = {
            androidx.compose.foundation.layout.Column(
                verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(AgclioDesign.spacing.md)
            ) {
                header?.invoke()
                ai.antigem.ui.agents.ProviderAccountHeroCard(
                    agent = ai.antigem.domain.model.AgentKind.CLAUDE,
                    title = claudeTitle,
                    statusBadge = accountBadge,
                    statusTone = claudeTone,
                    cardBg = cardBg,
                    signedIn = auth?.loggedIn == true,
                    showVerifiedBadge = state == ClaudeStatus.READY,
                    avatarEmail = auth?.email.orEmpty(),
                    avatarName = auth?.email.orEmpty().ifBlank { "Claude" },
                    lifecycleDot = state == ClaudeStatus.READY,
                )
            }
        },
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
    LaunchedEffect(Unit) {
        deps.config.messages.collect { AppToastHelper.showToast(it) }
    }
    val runtime by remember(context) { ai.antigem.data.local.RuntimeEnvironments.observeCurrent(context) }
        .collectAsStateWithLifecycle(initialValue = ai.antigem.data.local.RuntimeEnvironments.current(context))
    val auth = remember(context) { ai.antigem.data.preferences.AuthPreferences.getInstance(context) }
    val remote by remember(auth) { auth.observeRemoteMode() }.collectAsStateWithLifecycle(initialValue = ai.antigem.data.preferences.AuthPreferences.currentRemoteMode)
    val endpoint by auth.agyBridgeHttpUrl.collectAsStateWithLifecycle(initialValue = ai.antigem.data.preferences.AuthPreferences.currentBridgeHttpUrl)
    // the plugin catalog is a lazy list of its own (thousands of entries); every other page scrolls as a whole
    if (page == ClaudeSettingsPage.PLUGINS) {
        androidx.compose.runtime.key(runtime.id, remote, endpoint) { PluginsPage(deps) }
        return
    }
    SettingsPageBody {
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
                    val project by ai.antigem.data.daemon.IdeDaemonManager.activeProject.collectAsStateWithLifecycle()
                    androidx.compose.runtime.key(project?.path) { MemoryPage(deps) }
                }
                ClaudeSettingsPage.HOOKS -> HooksPage(deps)
                ClaudeSettingsPage.ADVANCED -> AdvancedPage(deps)
            }
        }
    }
}

@Composable
internal fun SectionTitle(text: String) {
    DsSectionHeader(text)
}

@Composable
internal fun Hint(text: String) {
    Text(text, style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun scopeLabel(scope: String) = when (scope) {
    "user" -> stringResource(R.string.claude_mcp_scope_user)
    "local" -> stringResource(R.string.claude_mcp_scope_local)
    "project" -> stringResource(R.string.claude_mcp_scope_project)
    else -> scope
}
