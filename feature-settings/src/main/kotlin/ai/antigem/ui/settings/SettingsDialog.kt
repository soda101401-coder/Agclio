package ai.antigem.ui.settings

import ai.antigem.data.local.sharedBridgeScope

import ai.antigem.ui.designsystem.SettingsRowItem

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.theme.AppColors
import ai.antigem.core.resources.R
import ai.antigem.data.remote.AgyHubClient
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import ai.antigem.data.agent.agy.AgyMcpManager
import ai.antigem.data.agent.agy.AgyPluginsManager
import ai.antigem.data.agent.agy.AgySecuritySettingsManager
import ai.antigem.data.daemon.ProjectItem
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.components.bouncyVerticalScroll
import ai.antigem.ui.designsystem.DsAnchoredChoiceRow
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.dsGroupedCanvasColor
import ai.antigem.ui.designsystem.DsPageFrame
import ai.antigem.ui.designsystem.LocalPageHeaderHeight
import ai.antigem.ui.designsystem.dsGroupedCardColor
import androidx.annotation.StringRes
import ai.antigem.navigation.AppPageNavDisplay
import ai.antigem.navigation.rememberAppPredictiveBackProgress
import ai.antigem.navigation.appPredictiveBackForeground
import androidx.compose.foundation.background
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import ai.antigem.theme.QuotaGreen
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsStatusTone
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

enum class SettingsSection(
    val title: String,
    val subtitle: String,
    @StringRes val titleRes: Int,
    @StringRes val subtitleRes: Int
) {
    MAIN("Settings & Preferences", "Configure your Agclio experience", R.string.settings_section_main_title, R.string.settings_section_main_subtitle),
    APPEARANCE("Appearance", "Theme, colors and chat text size", R.string.settings_section_appearance_title, R.string.settings_section_appearance_subtitle),
    CHAT("Chat", "Chat display, context placement, notifications & Dynamic Island", R.string.settings_section_chat_title, R.string.settings_section_chat_subtitle),
    VOICE("Voice & Speech", "Dictation, read aloud, full-duplex voice mode & offline models", R.string.settings_section_voice_title, R.string.settings_section_voice_subtitle),
    STEM_RENDERING("STEM & diagrams", "Chat diagrams, interactive previews and chemical equations", R.string.settings_section_stem_rendering_title, R.string.settings_section_stem_rendering_subtitle),
    SERVERS("Where agents run", "This phone (independent Linux) or your server, and how the app reaches it", R.string.settings_section_servers_title, R.string.settings_section_servers_subtitle),
    EXTENSIONS("Shared extensions", "Shared MCP servers & skills assigned across agents (per-agent configs stay separate)", R.string.settings_section_extensions_title, R.string.settings_section_extensions_subtitle),
    SLASH_COMMANDS("Slash Commands", "Your own / commands and what they expand to", R.string.settings_section_slash_commands_title, R.string.settings_section_slash_commands_subtitle),
    MCP("MCP Servers", "Model Context Protocol tools & integrations", R.string.settings_section_mcp_title, R.string.settings_section_mcp_subtitle),
    SKILLS_PLUGINS("Skills & Plugins", "Agent capabilities, Google plugins, and extensions", R.string.settings_section_skills_plugins_title, R.string.settings_section_skills_plugins_subtitle),
    TERMINAL("Terminal", "Local shell and SSH connection for terminal tabs", R.string.settings_section_terminal_title, R.string.settings_section_terminal_subtitle),
    WEB_PREVIEW("Web Preview", "Interactive overlays, HMR feedback and diagnostics", R.string.settings_section_web_preview_title, R.string.settings_section_web_preview_subtitle),
    BACKUPS("Backups & Restore", "Backup rootfs environment and AGY chat histories", R.string.settings_section_backups_title, R.string.settings_section_backups_subtitle),
    DATA_PROTECTION("Data Loss Protection", "Uninstall shield & App Info clear data protection", R.string.settings_section_data_protection_title, R.string.settings_section_data_protection_subtitle),
    TOKEN_STATS("Token statistics", "Daily, weekly and monthly token usage across models and engines", R.string.settings_section_token_stats_title, R.string.settings_section_token_stats_subtitle),
    TOKEN_STATS_DETAIL("All models", "Full ranked token and cost breakdown", R.string.token_stats_all_models, R.string.settings_section_token_stats_subtitle),
    STORAGE_MANAGEMENT("Space manager", "Storage breakdown, one-click cache cleanup, redundant tools & history", R.string.settings_dialog_open_space_manager_preview, R.string.manage_space_activity_total_app_footprint),
    PROJECT_CHECKPOINTS("Project checkpoints", "Go back to before any chat message: files restored with a preview", R.string.settings_section_project_checkpoints_title, R.string.settings_section_project_checkpoints_subtitle),
    COMMANDS("Commands & Permissions", "Auto-run policy, sandbox mode, and tool approvals", R.string.settings_section_commands_title, R.string.settings_section_commands_subtitle),
    ANTIGRAVITY("Antigravity", "Account & CLI, MCP servers, skills & plugins, commands & permissions", R.string.settings_section_antigravity_title, R.string.settings_section_antigravity_subtitle),
    AGY_CLI("Account & CLI", "Google sign-in, agy version and install, on this device or the server", R.string.settings_section_agy_cli_title, R.string.settings_section_agy_cli_subtitle),
    AGY_CLI_SETTINGS("CLI Settings", "Edit native antigravity-cli settings.json and per-tool options", R.string.settings_section_agy_cli_settings_title, R.string.settings_section_agy_cli_settings_subtitle),
    AGY_HOOKS_RULES("Hooks & Rules", "Manage hooks.json, rules, skills manifests and native plugins", R.string.settings_section_agy_hooks_rules_title, R.string.settings_section_agy_hooks_rules_subtitle),
    AGY_AGENTS("Agent Definitions", "View and edit custom subagent definitions", R.string.settings_section_agy_agents_title, R.string.settings_section_agy_agents_subtitle),
    CLAUDE("Claude Code", "Account, models, permissions, MCP, plugins & memory", R.string.settings_section_claude_title, R.string.settings_section_claude_subtitle),
    /** One Claude Code page (which one: the dialog's claudePage). */
    CLAUDE_PAGE("Claude Code", "Account, models, permissions, MCP, plugins & memory", R.string.settings_section_claude_title, R.string.settings_section_claude_subtitle),
    OPENCODE("OpenCode", "CLI, providers, custom OpenAI-compatible endpoints & approvals", R.string.settings_section_opencode_title, R.string.settings_section_opencode_subtitle),
    /** One OpenCode page (which one: the dialog's openCodePage). */
    OPENCODE_PAGE("OpenCode", "CLI, providers, endpoints, MCP & approvals", R.string.settings_section_opencode_title, R.string.settings_section_opencode_page_subtitle),
    CODEX("Codex", "Account & CLI, usage limits, permissions, MCP", R.string.settings_section_codex_title, R.string.settings_section_codex_subtitle),
    /** One Codex page (which one: the dialog's codexPage). */
    CODEX_PAGE("Codex", "Account & CLI, usage limits, permissions, MCP", R.string.settings_section_codex_title, R.string.settings_section_codex_subtitle),
    DSH("DeepSeek DSH", "DeepSeek official OAuth sign-in, local engine, models & skills", R.string.settings_section_dsh_title, R.string.settings_section_dsh_subtitle),
    /** One DeepSeek DSH page (which one: the dialog's dshPage). */
    DSH_PAGE("DeepSeek DSH", "DeepSeek official OAuth sign-in, local engine, models & skills", R.string.settings_section_dsh_title, R.string.settings_section_dsh_subtitle),
    DSH_ACCOUNT_SERVER("Engine & connection", "Configure the DSH engine for sign-in", R.string.agclio_settings_dsh_page_server, R.string.settings_section_dsh_subtitle),
    PASEO("Paseo", "Daemon connection, workspaces, providers, models and execution", R.string.settings_section_paseo_title, R.string.settings_section_paseo_subtitle),
    AGENTS("Agent Management", "Enable or disable agents and configure ACP runtime modes", R.string.settings_section_agents_title, R.string.settings_section_agents_subtitle),
    UNIFIED_PROVIDERS("Unified Providers", "Schema-driven settings for all CLI runtimes", R.string.settings_section_agents_title, R.string.settings_section_agents_subtitle),
    AGENT_TEAM("Agent Team", "Manage team roles, sync status, and standalone Markdown job descriptions", R.string.settings_section_agent_team_title, R.string.settings_section_agent_team_subtitle),
    APP_RUNTIME_STRATEGY("App runtime strategy", "Manage local agent startup and idle retention", R.string.settings_app_runtime_strategy, R.string.settings_app_runtime_strategy_subtitle),
    GLOBAL_CONTEXT("Global context", "App message prefixes and user-level CLI global instructions (excludes project files)", R.string.settings_section_global_context_title, R.string.settings_section_global_context_subtitle),
    AGENT_MEMORY("Agent memory", "Built-in Memory MCP, native agent memory, knowledge distribution & shared memories", R.string.settings_section_agent_memory_title, R.string.settings_section_agent_memory_subtitle),
    AGENT_HISTORY("Preserved legacy chats", "View, edit or remove preserved legacy chat copies (separate from native sessions)", R.string.settings_section_agent_history_title, R.string.settings_section_agent_history_subtitle),
    SHARED_TOOLS("Components & tools", "Manage versioned dev toolchains mounted into compatible independent Linux sessions", R.string.shared_tools_title, R.string.shared_tools_description),
    GITHUB("GitHub", "Sign in with the GitHub CLI, your repositories and git credentials", R.string.settings_section_github_title, R.string.settings_section_github_subtitle),
    ADB_CONNECT("ADB & Shizuku", "Run Android shell commands from Linux or connect ADB", R.string.settings_section_adb_connect_title, R.string.settings_section_adb_connect_subtitle),
    ANDROID_AUTOMATION("Android Automation", "Let AI agents see and control this phone", R.string.settings_section_android_automation_title, R.string.settings_section_android_automation_subtitle),
    LOCAL_AUTOMATIONS("Local Automations", "On-device scheduled agent tasks without cloud servers", R.string.settings_section_local_automations_title, R.string.settings_section_local_automations_subtitle),
    ABOUT("About", "App version, updates & repository", R.string.settings_section_about_title, R.string.settings_section_about_subtitle);

    /** Where Back goes from this section. */
    val parent: SettingsSection get() = when (this) {
        AGY_CLI, COMMANDS, AGY_CLI_SETTINGS -> ANTIGRAVITY
        MCP, SKILLS_PLUGINS, AGY_HOOKS_RULES, AGY_AGENTS -> ANTIGRAVITY
        CLAUDE_PAGE -> CLAUDE
        OPENCODE_PAGE -> OPENCODE
        CODEX_PAGE -> CODEX
        DSH_PAGE -> DSH
        DSH_ACCOUNT_SERVER -> DSH_PAGE
        TOKEN_STATS_DETAIL -> TOKEN_STATS
        else -> MAIN
    }
}

/**
 * Shared application-lifetime sequential write scope for persisting settings so consecutive writes
 * execute in strict FIFO order and writes triggered right before leaving a settings page
 * ("modify and exit immediately") are never cancelled by composition disposal.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal val settingsWriteScope = kotlinx.coroutines.CoroutineScope(
    kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO.limitedParallelism(1)
)

/**
 * Settings navigation shell and page assembly entry point.
 * Each section subscribes directly to its own configuration/domain service so neither [SettingsDialog]
 * nor the caller (`ChatScreen`) holds or forwards per-page settings state.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SettingsDialog(
    authPreferences: AuthPreferences,
    agyIsServerOnline: StateFlow<Boolean?> = MutableStateFlow(null),
    agyIsBridgeOnline: StateFlow<Boolean?> = MutableStateFlow(null),
    agyAuthInfo: StateFlow<AgyHubClient.AgyAuthInfo> = MutableStateFlow(AgyHubClient.AgyAuthInfo()),
    onClearAgyCsrfToken: () -> Unit = {},
    onCancelAgyLogin: () -> Unit = {},
    onLogoutAgyHub: () -> Unit = {},
    mcpManager: AgyMcpManager,
    pluginsManager: AgyPluginsManager,
    securityManager: AgySecuritySettingsManager,
    claude: ai.antigem.ui.claude.ClaudeSettingsDeps? = null,
    openCode: ai.antigem.data.agent.opencode.OpenCodeSessionFacade? = null,
    codex: ai.antigem.data.agent.codex.CodexSessionFacade? = null,
    dsh: ai.antigem.data.agent.dsh.DshChatBackend? = null,
    paseo: ai.antigem.data.agent.paseo.PaseoV2Controller? = null,
    /** Antigravity's status and Google account, for its Account & CLI page (null: Antigravity is off). */
    agyStatus: ai.antigem.ui.agents.AgentStatusEntry? = null,
    enabledAgents: Set<ai.antigem.domain.model.AgentKind> = setOf(ai.antigem.domain.model.AgentKind.AGY),
    hasChosenAgents: Boolean = true,
    isApplyingAgents: Boolean = false,
    onApplyAgents: (Set<ai.antigem.domain.model.AgentKind>) -> Unit = {},
    /** Opens on this page; also switches to it while the dialog is open. */
    initialSection: SettingsSection? = null,
    initialClaudePage: ai.antigem.ui.claude.ClaudeSettingsPage? = null,
    /** Opens on this OpenCode page (e.g. OpenCode CLI from an Install button). */
    initialOpenCodePage: ai.antigem.ui.opencode.OpenCodeSettingsPage? = null,
    /** Opens on this Codex page (e.g. Account & CLI from an Install button). */
    initialCodexPage: ai.antigem.ui.codex.CodexSettingsPage? = null,
    /** Opens on this DeepSeek DSH page (e.g. Account & login or Engine). */
    initialDshPage: ai.antigem.ui.dsh.DshSettingsPage? = null,
    onOpenLocalTerminal: () -> Unit = {},
    /** Opens a project cloned from Settings → GitHub (the dialog closes itself). */
    onOpenProject: (ProjectItem) -> Unit = {},
    onDismiss: () -> Unit,
    isActive: Boolean = true,
    agySettingsUseAcp: Boolean? = null,
    onPredictiveDismiss: (() -> Unit)? = null,
    codexMcpThreadId: String? = null,
    agyConfigRuntimeId: String? = null,
    agyConfigWorkspace: String? = null,
    claudeMcpConversation: ai.antigem.domain.model.Conversation? = null,
    openCodeMcpConversation: ai.antigem.domain.model.Conversation? = null,
    returnToCaller: Boolean = false,
    teamModelCatalog: (ai.antigem.domain.model.AgentKind, String?) -> List<ai.antigem.domain.model.AiModel> = { _, _ -> emptyList() },
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val entrySection = when {
        initialSection != null -> initialSection
        initialCodexPage != null && codex != null && ai.antigem.domain.model.AgentKind.CODEX in enabledAgents -> SettingsSection.CODEX_PAGE
        initialDshPage != null && dsh != null && ai.antigem.domain.model.AgentKind.DSH in enabledAgents -> SettingsSection.DSH_PAGE
        initialOpenCodePage != null && openCode != null && ai.antigem.domain.model.AgentKind.OPENCODE in enabledAgents -> SettingsSection.OPENCODE_PAGE
        initialClaudePage != null && claude != null && ai.antigem.domain.model.AgentKind.CLAUDE in enabledAgents -> SettingsSection.CLAUDE_PAGE
        else -> SettingsSection.MAIN
    }
    var currentSection by rememberSaveable { mutableStateOf(entrySection) }
    var shortcutSources by rememberSaveable { mutableStateOf(emptyList<SettingsSection>()) }
    var runtimeBackRequest by remember { mutableStateOf(0) }
    var claudePage by rememberSaveable { mutableStateOf(initialClaudePage ?: ai.antigem.ui.claude.ClaudeSettingsPage.ACCOUNT) }
    var openCodePage by rememberSaveable { mutableStateOf(initialOpenCodePage ?: ai.antigem.ui.opencode.OpenCodeSettingsPage.SERVER) }
    var codexPage by rememberSaveable { mutableStateOf(initialCodexPage ?: ai.antigem.ui.codex.CodexSettingsPage.ACCOUNT) }
    var codexPluginEntry by remember { mutableStateOf<ai.antigem.ui.codex.CodexPluginEntry?>(null) }
    var dshPage by rememberSaveable { mutableStateOf(initialDshPage ?: ai.antigem.ui.dsh.DshSettingsPage.ACCOUNT) }
    var tokenStatsPeriod by rememberSaveable { mutableStateOf(ai.antigem.data.preferences.TokenStatsPeriod.DAY) }
    var tokenStatsOffset by rememberSaveable { mutableStateOf(0) }
    var tokenStatsDetailGroup by rememberSaveable { mutableStateOf(TokenGroupBy.MODEL) }
    var tokenStatsDetailMetric by rememberSaveable { mutableStateOf(TokenStatsMetric.TOKENS) }
    val entryKey = listOf(entrySection.name, initialClaudePage?.name, initialOpenCodePage?.name, initialCodexPage?.name, initialDshPage?.name)
        .joinToString(separator = "|") { it.orEmpty() }
    var appliedEntry by rememberSaveable { mutableStateOf(entryKey) }

    LaunchedEffect(entryKey, isActive) {
        if (isActive && appliedEntry != entryKey) {
            appliedEntry = entryKey
            shortcutSources = emptyList()
            currentSection = entrySection
            codexPluginEntry = null
            initialClaudePage?.let { claudePage = it }
            initialOpenCodePage?.let { openCodePage = it }
            initialCodexPage?.let { codexPage = it }
            initialDshPage?.let { dshPage = it }
        }
    }
    LaunchedEffect(enabledAgents) {
        when {
            currentSection == SettingsSection.CLAUDE_PAGE && ai.antigem.domain.model.AgentKind.CLAUDE !in enabledAgents ->
                currentSection = SettingsSection.CLAUDE
            currentSection == SettingsSection.CODEX_PAGE && ai.antigem.domain.model.AgentKind.CODEX !in enabledAgents ->
                currentSection = SettingsSection.CODEX
            currentSection == SettingsSection.OPENCODE_PAGE && ai.antigem.domain.model.AgentKind.OPENCODE !in enabledAgents ->
                currentSection = SettingsSection.OPENCODE
            (currentSection == SettingsSection.DSH_PAGE || currentSection == SettingsSection.DSH_ACCOUNT_SERVER) &&
                ai.antigem.domain.model.AgentKind.DSH !in enabledAgents ->
                currentSection = SettingsSection.DSH
        }
    }

    // Hoisted so the main list keeps its position while a sub-section is open
    val mainMenuScrollState = rememberScrollState()
    val activationContext = androidx.compose.ui.platform.LocalContext.current
    val activationRuntime by remember(activationContext) { ai.antigem.data.local.RuntimeEnvironments.observeCurrent(activationContext) }
        .collectAsState(initial = ai.antigem.data.local.RuntimeEnvironments.current(activationContext))
    val localRuntimeReady = activationRuntime.isInstalled && activationRuntime.supportsStdio
    val agentRuntimeReady = localRuntimeReady || ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint()
    val dshRemote = ai.antigem.data.local.DshLocalRuntime.usesRemoteEndpoint(activationContext)
    fun providerReady(kind: ai.antigem.domain.model.AgentKind): Boolean = hasChosenAgents &&
        kind in enabledAgents && (agentRuntimeReady || kind == ai.antigem.domain.model.AgentKind.DSH && dshRemote)

    // The existing parent contract determines the destinations; only committed Back changes it.
    // Server settings own a pending-changes confirmation before leaving.
    val entryRoot = if (returnToCaller && entrySection != SettingsSection.SERVERS) entrySection else SettingsSection.MAIN
    val sectionStack = remember(currentSection, entryRoot, shortcutSources, isActive) {
        if (isActive) settingsNavigationPath(currentSection, entryRoot, shortcutSources)
        else listOf(currentSection)
    }
    fun openShortcut(source: SettingsSection, target: SettingsSection) {
        if (!isActive || currentSection != source) return
        shortcutSources = shortcutSources + source
        currentSection = target
    }
    fun navigateBackFrom(section: SettingsSection) {
        if (!isActive || currentSection != section) return
        val previous = sectionStack.getOrNull(sectionStack.lastIndex - 1) ?: return onDismiss()
        if (previous == shortcutSources.lastOrNull()) shortcutSources = shortcutSources.dropLast(1)
        currentSection = previous
    }
    val rootBackProgress = rememberAppPredictiveBackProgress(
        enabled = isActive && sectionStack.size == 1,
        holdOffscreenAfterCommit = true,
        routeKey = currentSection
    ) { previewed ->
        if (previewed && onPredictiveDismiss != null) onPredictiveDismiss()
        else onDismiss()
    }

    val canvasBg = dsGroupedCanvasColor()
    val cardBg = dsGroupedCardColor()
    val isDark = isAppInDarkTheme()
    val cardBorder = if (isDark) {
        BorderStroke(
            width = AgclioDesign.borders.hairline,
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
        )
    } else null

    // every list in settings bounces at its ends like iOS instead of Android's stretch
    ai.antigem.ui.components.ProvideBouncyOverscroll {
        Surface(
            modifier = Modifier
                .fillMaxSize()
                .appPredictiveBackForeground(rootBackProgress),
            color = canvasBg
        ) {
            AppPageNavDisplay(
                backStack = sectionStack,
                onBack = {
                    if (isActive && sectionStack.size > 1) {
                        if (currentSection == SettingsSection.SERVERS) runtimeBackRequest++
                        else navigateBackFrom(currentSection)
                    }
                },
                modifier = Modifier.fillMaxSize()
            ) { section ->
                val isRoot = section == SettingsSection.MAIN
                val isClaudePage = section == SettingsSection.CLAUDE_PAGE && claude != null && ai.antigem.domain.model.AgentKind.CLAUDE in enabledAgents
                val isOpenCodePage = section == SettingsSection.OPENCODE_PAGE && openCode != null && ai.antigem.domain.model.AgentKind.OPENCODE in enabledAgents
                val isCodexPage = section == SettingsSection.CODEX_PAGE && codex != null && ai.antigem.domain.model.AgentKind.CODEX in enabledAgents
                val activeDshPage = if (section == SettingsSection.DSH_ACCOUNT_SERVER) ai.antigem.ui.dsh.DshSettingsPage.SERVER else dshPage
                val isDshPage = (section == SettingsSection.DSH_PAGE || section == SettingsSection.DSH_ACCOUNT_SERVER) &&
                    dsh != null && ai.antigem.domain.model.AgentKind.DSH in enabledAgents
                val headerTitle = when {
                    isClaudePage -> stringResource(claudePage.titleRes)
                    isOpenCodePage -> stringResource(openCodePage.titleRes)
                    isCodexPage -> stringResource(codexPage.titleRes)
                    isDshPage -> stringResource(activeDshPage.titleRes)
                    section == SettingsSection.TOKEN_STATS_DETAIL -> stringResource(
                        when {
                            tokenStatsDetailMetric == TokenStatsMetric.COST && tokenStatsDetailGroup == TokenGroupBy.MODEL ->
                                R.string.token_stats_all_models_cost
                            tokenStatsDetailMetric == TokenStatsMetric.COST ->
                                R.string.token_stats_all_engines_cost
                            tokenStatsDetailGroup == TokenGroupBy.MODEL ->
                                R.string.token_stats_all_models
                            else ->
                                R.string.token_stats_all_engines
                        }
                    )
                    section == SettingsSection.UNIFIED_PROVIDERS -> section.title
                    else -> stringResource(section.titleRes)
                }
                val hasOwnHeader = section == SettingsSection.PROJECT_CHECKPOINTS ||
                    section == SettingsSection.GITHUB
                val brandAgent = when (section) {
                    SettingsSection.ANTIGRAVITY, SettingsSection.AGY_CLI,
                    SettingsSection.AGY_CLI_SETTINGS, SettingsSection.AGY_HOOKS_RULES, SettingsSection.AGY_AGENTS,
                    SettingsSection.COMMANDS, SettingsSection.MCP, SettingsSection.SKILLS_PLUGINS ->
                        ai.antigem.domain.model.AgentKind.AGY
                    SettingsSection.CODEX, SettingsSection.CODEX_PAGE -> ai.antigem.domain.model.AgentKind.CODEX
                    SettingsSection.OPENCODE, SettingsSection.OPENCODE_PAGE -> ai.antigem.domain.model.AgentKind.OPENCODE
                    SettingsSection.CLAUDE, SettingsSection.CLAUDE_PAGE -> ai.antigem.domain.model.AgentKind.CLAUDE
                    SettingsSection.DSH, SettingsSection.DSH_PAGE, SettingsSection.DSH_ACCOUNT_SERVER -> ai.antigem.domain.model.AgentKind.DSH
                    else -> null
                }
                val topBarActions = remember { SettingsTopBarActionsState() }
                CompositionLocalProvider(LocalSettingsTopBarActions provides topBarActions) {
                val sectionContent: @Composable () -> Unit = {
                    when (section) {
                        SettingsSection.MAIN -> MainSettingsMenuScreen(
                            authPrefs = authPreferences,
                            cardBg = cardBg,
                            scrollState = mainMenuScrollState,
                            enabledAgents = enabledAgents.filter(::providerReady).toSet(),
                            paseo = paseo,
                            onNavigate = { currentSection = it }
                        )

                        SettingsSection.PASEO -> if (paseo != null) {
                            val config by paseo.connectionConfig.collectAsState()
                            val observedScope by paseo.observedConfigScope.collectAsState()
                            val host = ai.antigem.data.preferences.AuthPreferences.hostOf(config.endpoint)
                            val external = observedScope == ai.antigem.data.local.RustPublicServices.sharedBridgeScope() &&
                                config.mode.name == "MANUAL" && host.isNotBlank() &&
                                !ai.antigem.data.preferences.AuthPreferences.isLoopbackHost(host)
                            if (agentRuntimeReady || external) PaseoSettingsScreen(paseo, onOpenAgents = { openShortcut(section, SettingsSection.AGENTS) })
                            else ai.antigem.ui.agents.AgentManagementLink(
                                onOpenAgents = { openShortcut(section, SettingsSection.AGENTS) },
                                onOpenRuntime = { openShortcut(section, SettingsSection.SERVERS) }
                            )
                        } else {
                            SettingsPageBody {
                                DsHintBanner(
                                    text = stringResource(R.string.agclio_settings_paseo_not_ready),
                                    tone = DsStatusTone.WARNING,
                                )
                            }
                        }

                        SettingsSection.APPEARANCE -> AppearanceSettingsScreen(
                            authPrefs = authPreferences,
                            cardBg = cardBg,
                            cardBorder = cardBorder
                        )

                        SettingsSection.CHAT -> ChatSettingsScreen(
                            authPrefs = authPreferences,
                            cardBg = cardBg
                        )

                        SettingsSection.VOICE -> VoiceSettingsScreen(cardBg = cardBg)

                        SettingsSection.EXTENSIONS -> ExtensionsMenuScreen(
                            mcpManager = mcpManager,
                            cardBg = cardBg,
                            claude = claude?.config, codex = codex, openCode = openCode,
                            enabledAgents = enabledAgents,
                            dsh = dsh,
                            openInstalled = SettingsSection.ANDROID_AUTOMATION in shortcutSources,
                            onOpenCodexSource = { entry ->
                                codexPage = ai.antigem.ui.codex.CodexSettingsPage.PLUGINS
                                codexPluginEntry = entry
                                openShortcut(section, SettingsSection.CODEX_PAGE)
                            },
                            onOpenPlugins = { agent ->
                                val target = when (agent) {
                                    ai.antigem.domain.model.AgentKind.AGY -> SettingsSection.SKILLS_PLUGINS
                                    ai.antigem.domain.model.AgentKind.CODEX -> {
                                        codexPage = ai.antigem.ui.codex.CodexSettingsPage.PLUGINS
                                        codexPluginEntry = ai.antigem.ui.codex.CodexPluginEntry.Discover
                                        SettingsSection.CODEX_PAGE
                                    }
                                    ai.antigem.domain.model.AgentKind.CLAUDE -> {
                                        claudePage = ai.antigem.ui.claude.ClaudeSettingsPage.PLUGINS
                                        SettingsSection.CLAUDE_PAGE
                                    }
                                    ai.antigem.domain.model.AgentKind.OPENCODE -> {
                                        openCodePage = ai.antigem.ui.opencode.OpenCodeSettingsPage.SKILLS
                                        SettingsSection.OPENCODE_PAGE
                                    }
                                    ai.antigem.domain.model.AgentKind.DSH -> {
                                        dshPage = ai.antigem.ui.dsh.DshSettingsPage.PLUGINS
                                        SettingsSection.DSH_PAGE
                                    }
                                }
                                openShortcut(section, target)
                            }
                        )

                        SettingsSection.SHARED_TOOLS -> SharedToolsScreen(
                            cardBg = cardBg,
                            onOpenServers = { openShortcut(section, SettingsSection.SERVERS) }
                        )

                        SettingsSection.SERVERS -> ServersSettingsRoute(
                            authPrefs = authPreferences,
                            isServerOnlineFlow = agyIsServerOnline,
                            isBridgeOnlineFlow = agyIsBridgeOnline,
                            onClearCsrfToken = onClearAgyCsrfToken,
                            cardBg = cardBg,
                            cardBorder = cardBorder,
                            onOpenLocalTerminal = onOpenLocalTerminal,
                            backRequest = runtimeBackRequest,
                            onNavigateBack = {
                                if (currentSection == SettingsSection.SERVERS) {
                                    if (returnToCaller && entrySection == SettingsSection.SERVERS) onDismiss()
                                    else navigateBackFrom(SettingsSection.SERVERS)
                                }
                            }
                        )

                        SettingsSection.SLASH_COMMANDS -> CustomSlashCommandsScreen()

                        SettingsSection.PROJECT_CHECKPOINTS -> ai.antigem.ui.checkpoint.ProjectCheckpointsScreen(
                            onBack = { currentSection = SettingsSection.PROJECT_CHECKPOINTS.parent }
                        )

                        SettingsSection.MCP -> McpSettingsScreen(
                            mcpManager = mcpManager,
                            cardBg = cardBg,
                            useNativeSettings = agySettingsUseAcp,
                            targetRuntimeId = agyConfigRuntimeId,
                            targetWorkspace = agyConfigWorkspace
                        )

                        SettingsSection.SKILLS_PLUGINS -> SkillsAndPluginsSettingsScreen(
                            pluginsManager = pluginsManager,
                            cardBg = cardBg,
                            cardBorder = cardBorder
                        )

                        SettingsSection.AGY_CLI_SETTINGS, SettingsSection.AGY_HOOKS_RULES, SettingsSection.AGY_AGENTS ->
                            if (providerReady(ai.antigem.domain.model.AgentKind.AGY)) {
                                when (section) {
                                    SettingsSection.AGY_CLI_SETTINGS -> AgyNativeConfigScreen(
                                        kind = ai.antigem.data.agent.agy.AgyNativeConfigKind.SETTINGS,
                                        showAcpControls = usesNativeAgySettings(),
                                        targetRuntimeId = agyConfigRuntimeId,
                                    )
                                    SettingsSection.AGY_HOOKS_RULES -> AgyNativeExtensionsScreen(initialTab = 0)
                                    else -> AgyNativeExtensionsScreen(initialTab = 2)
                                }
                            } else ai.antigem.ui.agents.AgentManagementLink(
                                onOpenAgents = { openShortcut(section, SettingsSection.AGENTS) },
                                onOpenRuntime = if (!agentRuntimeReady) ({ openShortcut(section, SettingsSection.SERVERS) }) else null
                            )

                        SettingsSection.TERMINAL -> TerminalSettingsScreen(
                            authPrefs = authPreferences,
                            onOpenSshConfig = { openShortcut(section, SettingsSection.SERVERS) }
                        )

                        SettingsSection.WEB_PREVIEW -> WebPreviewSettingsScreen()

                        SettingsSection.BACKUPS -> BackupsSettingsScreen(
                            cardBg = cardBg,
                            cardBorder = cardBorder
                        )

                        SettingsSection.DATA_PROTECTION -> DataProtectionSubScreen(cardBg = cardBg)

                        SettingsSection.STORAGE_MANAGEMENT -> ManageSpaceScreen(
                            onBack = { currentSection = SettingsSection.STORAGE_MANAGEMENT.parent },
                            onFactoryReset = {
                                (context.getSystemService(android.content.Context.ACTIVITY_SERVICE) as? android.app.ActivityManager)?.clearApplicationUserData()
                            },
                            showHeader = false,
                            applyPageGutter = true,
                        )

                        SettingsSection.COMMANDS -> if (agySettingsUseAcp ?: usesNativeAgySettings()) {
                            AgyNativeConfigScreen(ai.antigem.data.agent.agy.AgyNativeConfigKind.SETTINGS,
                                targetRuntimeId = agyConfigRuntimeId)
                        } else CommandsSettingsScreen(
                            authPrefs = authPreferences,
                            securityManager = securityManager,
                            cardBg = cardBg,
                            cardBorder = cardBorder
                        )

                        SettingsSection.AGENTS -> ai.antigem.ui.agents.AgentsSettingsPage(
                            enabled = enabledAgents,
                            hasChosenAgents = hasChosenAgents,
                            runtimeReady = agentRuntimeReady,
                            dshRemote = dshRemote,
                            isApplying = isApplyingAgents,
                            onApply = onApplyAgents,
                            onNavigate = { openShortcut(section, it) },
                            paseo = paseo
                        )

                        SettingsSection.UNIFIED_PROVIDERS -> if (agentRuntimeReady) ai.antigem.ui.unified.UnifiedProviderSettingsScreen(
                            onOpenLegacyProviderPage = { provider ->
                                val target = when (provider) {
                                    ai.antigem.data.session.ProviderId.CLAUDE -> SettingsSection.CLAUDE
                                    ai.antigem.data.session.ProviderId.CODEX -> SettingsSection.CODEX
                                    ai.antigem.data.session.ProviderId.OPENCODE -> SettingsSection.OPENCODE
                                    ai.antigem.data.session.ProviderId.DSH -> SettingsSection.DSH
                                    ai.antigem.data.session.ProviderId.AGY -> SettingsSection.ANTIGRAVITY
                                    ai.antigem.data.session.ProviderId.PASEO -> SettingsSection.PASEO
                                    ai.antigem.data.session.ProviderId.ACP -> SettingsSection.AGENTS
                                }
                                openShortcut(section, target)
                            },
                            onOpenCapabilityAction = { provider, category ->
                                when (category) {
                                    ai.antigem.ui.unified.UnifiedActionCategory.MCP -> when (provider) {
                                        ai.antigem.data.session.ProviderId.CLAUDE -> {
                                            claudePage = ai.antigem.ui.claude.ClaudeSettingsPage.MCP
                                            openShortcut(section, SettingsSection.CLAUDE_PAGE)
                                        }
                                        ai.antigem.data.session.ProviderId.CODEX -> {
                                            codexPage = ai.antigem.ui.codex.CodexSettingsPage.MCP
                                            openShortcut(section, SettingsSection.CODEX_PAGE)
                                        }
                                        ai.antigem.data.session.ProviderId.OPENCODE -> {
                                            openCodePage = ai.antigem.ui.opencode.OpenCodeSettingsPage.MCP
                                            openShortcut(section, SettingsSection.OPENCODE_PAGE)
                                        }
                                        ai.antigem.data.session.ProviderId.DSH -> {
                                            dshPage = ai.antigem.ui.dsh.DshSettingsPage.MCP
                                            openShortcut(section, SettingsSection.DSH_PAGE)
                                        }
                                        ai.antigem.data.session.ProviderId.AGY -> openShortcut(section, SettingsSection.MCP)
                                        ai.antigem.data.session.ProviderId.PASEO -> openShortcut(section, SettingsSection.PASEO)
                                        ai.antigem.data.session.ProviderId.ACP -> openShortcut(section, SettingsSection.EXTENSIONS)
                                    }
                                    ai.antigem.ui.unified.UnifiedActionCategory.HOOKS -> when (provider) {
                                        ai.antigem.data.session.ProviderId.CLAUDE -> {
                                            claudePage = ai.antigem.ui.claude.ClaudeSettingsPage.HOOKS
                                            openShortcut(section, SettingsSection.CLAUDE_PAGE)
                                        }
                                        ai.antigem.data.session.ProviderId.CODEX -> {
                                            codexPage = ai.antigem.ui.codex.CodexSettingsPage.HOOKS
                                            openShortcut(section, SettingsSection.CODEX_PAGE)
                                        }
                                        ai.antigem.data.session.ProviderId.AGY -> openShortcut(section, SettingsSection.AGY_HOOKS_RULES)
                                        else -> openShortcut(section, SettingsSection.EXTENSIONS)
                                    }
                                    ai.antigem.ui.unified.UnifiedActionCategory.RULES -> when (provider) {
                                        ai.antigem.data.session.ProviderId.CODEX -> {
                                            codexPage = ai.antigem.ui.codex.CodexSettingsPage.RULES
                                            openShortcut(section, SettingsSection.CODEX_PAGE)
                                        }
                                        ai.antigem.data.session.ProviderId.CLAUDE -> {
                                            claudePage = ai.antigem.ui.claude.ClaudeSettingsPage.PERMISSIONS
                                            openShortcut(section, SettingsSection.CLAUDE_PAGE)
                                        }
                                        ai.antigem.data.session.ProviderId.AGY -> openShortcut(section, SettingsSection.AGY_HOOKS_RULES)
                                        else -> openShortcut(section, SettingsSection.COMMANDS)
                                    }
                                    ai.antigem.ui.unified.UnifiedActionCategory.MEMORY -> when (provider) {
                                        ai.antigem.data.session.ProviderId.CLAUDE -> {
                                            claudePage = ai.antigem.ui.claude.ClaudeSettingsPage.MEMORY
                                            openShortcut(section, SettingsSection.CLAUDE_PAGE)
                                        }
                                        ai.antigem.data.session.ProviderId.CODEX -> {
                                            codexPage = ai.antigem.ui.codex.CodexSettingsPage.MEMORY
                                            openShortcut(section, SettingsSection.CODEX_PAGE)
                                        }
                                        else -> openShortcut(section, SettingsSection.AGENT_MEMORY)
                                    }
                                    ai.antigem.ui.unified.UnifiedActionCategory.INSTRUCTIONS -> when (provider) {
                                        ai.antigem.data.session.ProviderId.OPENCODE -> {
                                            openCodePage = ai.antigem.ui.opencode.OpenCodeSettingsPage.INSTRUCTIONS
                                            openShortcut(section, SettingsSection.OPENCODE_PAGE)
                                        }
                                        ai.antigem.data.session.ProviderId.DSH -> {
                                            dshPage = ai.antigem.ui.dsh.DshSettingsPage.INSTRUCTIONS
                                            openShortcut(section, SettingsSection.DSH_PAGE)
                                        }
                                        else -> openShortcut(section, SettingsSection.GLOBAL_CONTEXT)
                                    }
                                    ai.antigem.ui.unified.UnifiedActionCategory.SCHEDULES -> when (provider) {
                                        ai.antigem.data.session.ProviderId.DSH -> {
                                            dshPage = ai.antigem.ui.dsh.DshSettingsPage.SCHEDULES
                                            openShortcut(section, SettingsSection.DSH_PAGE)
                                        }
                                        else -> openShortcut(section, SettingsSection.LOCAL_AUTOMATIONS)
                                    }
                                    ai.antigem.ui.unified.UnifiedActionCategory.CUSTOM_PROVIDERS -> when (provider) {
                                        ai.antigem.data.session.ProviderId.CLAUDE -> {
                                            claudePage = ai.antigem.ui.claude.ClaudeSettingsPage.PROVIDERS
                                            openShortcut(section, SettingsSection.CLAUDE_PAGE)
                                        }
                                        ai.antigem.data.session.ProviderId.OPENCODE -> {
                                            openCodePage = ai.antigem.ui.opencode.OpenCodeSettingsPage.PROVIDERS
                                            openShortcut(section, SettingsSection.OPENCODE_PAGE)
                                        }
                                        ai.antigem.data.session.ProviderId.DSH -> {
                                            dshPage = ai.antigem.ui.dsh.DshSettingsPage.MODELS
                                            openShortcut(section, SettingsSection.DSH_PAGE)
                                        }
                                        else -> openShortcut(section, SettingsSection.AGENTS)
                                    }
                                    ai.antigem.ui.unified.UnifiedActionCategory.WEB_CONSOLE -> openShortcut(section, SettingsSection.WEB_PREVIEW)
                                }
                            },
                        ) else ai.antigem.ui.agents.AgentManagementLink(
                            onOpenAgents = { openShortcut(section, SettingsSection.AGENTS) },
                            onOpenRuntime = { openShortcut(section, SettingsSection.SERVERS) }
                        )

                        SettingsSection.AGENT_TEAM -> ai.antigem.ui.team.AgentTeamManagementScreen(
                            teamModelCatalog = teamModelCatalog,
                        )

                        SettingsSection.APP_RUNTIME_STRATEGY -> AppRuntimeStrategySettings()
                        SettingsSection.GLOBAL_CONTEXT -> GlobalContextScreen(codex)
                        SettingsSection.AGENT_MEMORY -> AgentMemoryScreen(
                            onOpenClaudeMemory = if (claude != null && ai.antigem.domain.model.AgentKind.CLAUDE in enabledAgents) ({
                                claudePage = ai.antigem.ui.claude.ClaudeSettingsPage.MEMORY
                                openShortcut(section, SettingsSection.CLAUDE_PAGE)
                            }) else null,
                            onOpenCodexMemory = if (codex != null && ai.antigem.domain.model.AgentKind.CODEX in enabledAgents) ({
                                codexPage = ai.antigem.ui.codex.CodexSettingsPage.MEMORY
                                openShortcut(section, SettingsSection.CODEX_PAGE)
                            }) else null
                        )
                        SettingsSection.AGENT_HISTORY -> AgentHistoryScreen()
                        SettingsSection.STEM_RENDERING -> StemRenderingScreen()

                        SettingsSection.ANTIGRAVITY -> if (providerReady(ai.antigem.domain.model.AgentKind.AGY)) {
                            AntigravitySettingsMenu(
                                securityManager = securityManager,
                                mcpManager = mcpManager,
                                cardBg = cardBg,
                                header = {
                                    Column(Modifier.padding(top = LocalPageHeaderHeight.current)) {
                                        ai.antigem.ui.agents.AgentTransportCard(ai.antigem.domain.model.AgentKind.AGY)
                                    }
                                },
                                onNavigate = { currentSection = it }
                            )
                        } else {
                            ai.antigem.ui.agents.AgentManagementLink(
                                onOpenAgents = { openShortcut(section, SettingsSection.AGENTS) },
                                onOpenRuntime = if (!agentRuntimeReady) ({ openShortcut(section, SettingsSection.SERVERS) }) else null
                            )
                        }

                        SettingsSection.AGY_CLI -> if (providerReady(ai.antigem.domain.model.AgentKind.AGY)) AgyCliSettingsRoute(
                            useAcp = agySettingsUseAcp,
                            agyAuthInfo = agyAuthInfo,
                            onCancelSignIn = onCancelAgyLogin,
                            onSignOut = onLogoutAgyHub,
                            agyStatus = agyStatus
                        ) else ai.antigem.ui.agents.AgentManagementLink(
                            onOpenAgents = { openShortcut(section, SettingsSection.AGENTS) },
                            onOpenRuntime = if (!agentRuntimeReady) ({ openShortcut(section, SettingsSection.SERVERS) }) else null
                        )

                        SettingsSection.CLAUDE -> if (providerReady(ai.antigem.domain.model.AgentKind.CLAUDE) && claude != null) {
                            ai.antigem.ui.claude.ClaudeSettingsGroup(
                                deps = claude,
                                cardBg = cardBg,
                                header = {
                                    Column(Modifier.padding(top = LocalPageHeaderHeight.current)) {
                                        ai.antigem.ui.agents.AgentTransportCard(ai.antigem.domain.model.AgentKind.CLAUDE)
                                    }
                                }
                            ) { page ->
                                claudePage = page
                                currentSection = SettingsSection.CLAUDE_PAGE
                            }
                        } else {
                            ai.antigem.ui.agents.AgentManagementLink(
                                onOpenAgents = { openShortcut(section, SettingsSection.AGENTS) },
                                onOpenRuntime = if (!agentRuntimeReady) ({ openShortcut(section, SettingsSection.SERVERS) }) else null
                            )
                        }

                        SettingsSection.OPENCODE -> if (providerReady(ai.antigem.domain.model.AgentKind.OPENCODE) && openCode != null) {
                            ai.antigem.ui.opencode.OpenCodeSettingsGroup(
                                backend = openCode,
                                cardBg = cardBg,
                                header = {
                                    Column(Modifier.padding(top = LocalPageHeaderHeight.current)) {
                                        ai.antigem.ui.agents.AgentTransportCard(ai.antigem.domain.model.AgentKind.OPENCODE)
                                    }
                                }
                            ) { page ->
                                openCodePage = page
                                currentSection = SettingsSection.OPENCODE_PAGE
                            }
                        } else {
                            ai.antigem.ui.agents.AgentManagementLink(
                                onOpenAgents = { openShortcut(section, SettingsSection.AGENTS) },
                                onOpenRuntime = if (!agentRuntimeReady) ({ openShortcut(section, SettingsSection.SERVERS) }) else null
                            )
                        }

                        SettingsSection.CODEX -> if (providerReady(ai.antigem.domain.model.AgentKind.CODEX) && codex != null) {
                            ai.antigem.ui.codex.CodexSettingsGroup(
                                backend = codex,
                                cardBg = cardBg,
                                header = {
                                    Column(Modifier.padding(top = LocalPageHeaderHeight.current)) {
                                        ai.antigem.ui.agents.AgentTransportCard(ai.antigem.domain.model.AgentKind.CODEX)
                                    }
                                }
                            ) { page ->
                                codexPage = page
                                codexPluginEntry = null
                                currentSection = SettingsSection.CODEX_PAGE
                            }
                        } else {
                            ai.antigem.ui.agents.AgentManagementLink(
                                onOpenAgents = { openShortcut(section, SettingsSection.AGENTS) },
                                onOpenRuntime = if (!agentRuntimeReady) ({ openShortcut(section, SettingsSection.SERVERS) }) else null
                            )
                        }

                        SettingsSection.CODEX_PAGE -> if (codex != null && providerReady(ai.antigem.domain.model.AgentKind.CODEX)) {
                            ai.antigem.ui.codex.CodexSettingsScreen(
                                codex, codexPage, mcpThreadId = codexMcpThreadId,
                                pluginEntry = codexPluginEntry,
                            )
                        } else {
                            ai.antigem.ui.agents.AgentManagementLink(
                                onOpenAgents = { openShortcut(section, SettingsSection.AGENTS) },
                                onOpenRuntime = if (!agentRuntimeReady) ({ openShortcut(section, SettingsSection.SERVERS) }) else null
                            )
                        }

                        SettingsSection.OPENCODE_PAGE -> if (openCode != null && providerReady(ai.antigem.domain.model.AgentKind.OPENCODE)) {
                            ai.antigem.ui.opencode.OpenCodeSettingsScreen(openCode, openCodePage, mcpConversation = openCodeMcpConversation)
                        } else {
                            ai.antigem.ui.agents.AgentManagementLink(
                                onOpenAgents = { openShortcut(section, SettingsSection.AGENTS) },
                                onOpenRuntime = if (!agentRuntimeReady) ({ openShortcut(section, SettingsSection.SERVERS) }) else null
                            )
                        }

                        SettingsSection.CLAUDE_PAGE -> if (claude != null && providerReady(ai.antigem.domain.model.AgentKind.CLAUDE)) {
                            ai.antigem.ui.claude.ClaudeSettingsScreen(claude, claudePage, mcpConversation = claudeMcpConversation) { navigateBackFrom(section) }
                        } else {
                            ai.antigem.ui.agents.AgentManagementLink(
                                onOpenAgents = { openShortcut(section, SettingsSection.AGENTS) },
                                onOpenRuntime = if (!agentRuntimeReady) ({ openShortcut(section, SettingsSection.SERVERS) }) else null
                            )
                        }

                        SettingsSection.DSH -> if (providerReady(ai.antigem.domain.model.AgentKind.DSH) && dsh != null) {
                            ai.antigem.ui.dsh.DshSettingsGroup(
                                backend = dsh,
                                cardBg = cardBg,
                                header = {
                                    Column(Modifier.padding(top = LocalPageHeaderHeight.current)) {
                                        ai.antigem.ui.agents.AgentTransportCard(ai.antigem.domain.model.AgentKind.DSH)
                                    }
                                }
                            ) { page ->
                                dshPage = page
                                currentSection = SettingsSection.DSH_PAGE
                            }
                        } else {
                            ai.antigem.ui.agents.AgentManagementLink(
                                onOpenAgents = { openShortcut(section, SettingsSection.AGENTS) },
                                onOpenRuntime = if (!agentRuntimeReady && !dshRemote) ({ openShortcut(section, SettingsSection.SERVERS) }) else null
                            )
                        }

                        SettingsSection.DSH_PAGE, SettingsSection.DSH_ACCOUNT_SERVER -> if (isDshPage && providerReady(ai.antigem.domain.model.AgentKind.DSH) && dsh != null) {
                            ai.antigem.ui.dsh.DshSettingsScreen(dsh, activeDshPage,
                                onOpenServer = {
                                    if (isActive && currentSection == section) currentSection = SettingsSection.DSH_ACCOUNT_SERVER
                                })
                        } else {
                            ai.antigem.ui.agents.AgentManagementLink(
                                onOpenAgents = { openShortcut(section, SettingsSection.AGENTS) },
                                onOpenRuntime = if (!agentRuntimeReady && !dshRemote) ({ openShortcut(section, SettingsSection.SERVERS) }) else null
                            )
                        }

                        SettingsSection.GITHUB -> GitHubScreen(
                            cardBg = cardBg,
                            onBack = { currentSection = SettingsSection.GITHUB.parent },
                            onOpenProject = { project ->
                                onOpenProject(project)
                                onDismiss()
                            },
                            onOpenServers = { openShortcut(section, SettingsSection.SERVERS) }
                        )

                        SettingsSection.ADB_CONNECT -> AdbConnectScreen(
                            cardBg = cardBg,
                            onOpenServers = { openShortcut(section, SettingsSection.SERVERS) }
                        )

                        SettingsSection.ANDROID_AUTOMATION -> AndroidAutomationScreen(
                            cardBg = cardBg,
                            cardBorder = cardBorder,
                            onOpenAdbConnect = { openShortcut(section, SettingsSection.ADB_CONNECT) }
                        )

                        SettingsSection.LOCAL_AUTOMATIONS -> LocalAutomationsScreen(
                            cardBg = cardBg,
                            codex = codex.takeIf { providerReady(ai.antigem.domain.model.AgentKind.CODEX) }
                        )

                        SettingsSection.TOKEN_STATS -> TokenStatsScreen(
                            period = tokenStatsPeriod,
                            offset = tokenStatsOffset,
                            onPeriodChange = { tokenStatsPeriod = it },
                            onOffsetChange = { tokenStatsOffset = it },
                            onOpenFullList = { group, metric ->
                                tokenStatsDetailGroup = group
                                tokenStatsDetailMetric = metric
                                openShortcut(section, SettingsSection.TOKEN_STATS_DETAIL)
                            },
                        )

                        SettingsSection.TOKEN_STATS_DETAIL -> TokenStatsFullListScreen(
                            period = tokenStatsPeriod,
                            offset = tokenStatsOffset,
                            groupBy = tokenStatsDetailGroup,
                            initialMetric = tokenStatsDetailMetric,
                        )

                        SettingsSection.ABOUT -> AboutSubScreen(cardBg = cardBg)
                    }
                }
                if (hasOwnHeader) {
                    sectionContent()
                } else {
                    DsPageFrame(
                        overlayHeader = true,
                        containerColor = canvasBg,
                        // Protect the top and sides; scroll containers still own the bottom navigation inset.
                        insets = WindowInsets.safeDrawing
                            .only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top)
                            .union(WindowInsets.imeAnimationTarget),
                        header = {
                            SettingsTopBar(
                                title = headerTitle,
                                onBack = {
                                    if (isRoot || section == entryRoot) onDismiss()
                                    else if (section == SettingsSection.SERVERS) runtimeBackRequest++
                                    else navigateBackFrom(section)
                                },
                                close = isRoot,
                                titleLeading = when {
                                    brandAgent != null -> {
                                        @Composable {
                                            ai.antigem.ui.components.AgentBrandLogo(brandAgent, size = 24.dp)
                                        }
                                    }
                                    section == SettingsSection.PASEO -> {
                                        @Composable {
                                            ai.antigem.ui.components.BrandLogo(ai.antigem.ui.components.BrandMarks.PASEO, size = 24.dp)
                                        }
                                    }
                                    else -> null
                                },
                                actions = {
                                    topBarActions.content?.invoke(this)
                                }
                            )
                        }
                    ) {
                        sectionContent()
                    }
                }
                }
            }
        }
    } // ProvideBouncyOverscroll
}

@Composable
internal fun SettingsNumberMenu(
    title: String,
    selected: Int,
    values: List<Int>,
    label: (Int) -> String,
    onSelect: (Int) -> Unit
) {
    DsAnchoredChoiceRow(
        title = title,
        options = values.map { DsSegmentOption(it, label(it)) },
        selected = selected,
        onSelect = onSelect
    )
}
