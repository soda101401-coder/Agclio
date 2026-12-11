package ai.antigem.ui.settings

import ai.antigem.ui.designsystem.SettingsRowItem

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.theme.AppColors
import ai.antigem.core.resources.R
import ai.antigem.data.agent.agy.AgyChatBackend
import ai.antigem.data.agent.agy.AgyMcpManager
import ai.antigem.data.agent.agy.AgyPluginsManager
import ai.antigem.data.agent.agy.AgySecuritySettingsManager
import ai.antigem.data.daemon.ProjectItem
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.components.bouncyVerticalScroll
import ai.antigem.ui.designsystem.DsAnchoredChoiceRow
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.dsGroupedCanvasColor
import ai.antigem.ui.designsystem.DsEdge
import ai.antigem.ui.designsystem.DsMaterialHost
import ai.antigem.ui.designsystem.dsEdgeMaterial
import ai.antigem.ui.designsystem.dsMaterialSource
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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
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
    CHAT("Chat", "Chat message display, workspace grouping, notifications & rendering", R.string.settings_section_chat_title, R.string.settings_section_chat_subtitle),
    STEM_RENDERING("STEM & diagrams", "Chemistry, graphs, geometry, simulations, circuits and offline Mermaid in chats", R.string.settings_section_stem_rendering_title, R.string.settings_section_stem_rendering_subtitle),
    SERVERS("Where agents run", "This phone (built-in environment or Ubuntu chroot) or your server, and how the app reaches it", R.string.settings_section_servers_title, R.string.settings_section_servers_subtitle),
    EXTENSIONS("Shared extensions", "Shared MCP servers & skills assigned across agents (per-agent configs stay separate)", R.string.settings_section_extensions_title, R.string.settings_section_extensions_subtitle),
    SLASH_COMMANDS("Slash Commands", "Your own / commands and what they expand to", R.string.settings_section_slash_commands_title, R.string.settings_section_slash_commands_subtitle),
    MCP("MCP Servers", "Model Context Protocol tools & integrations", R.string.settings_section_mcp_title, R.string.settings_section_mcp_subtitle),
    SKILLS_PLUGINS("Skills & Plugins", "Agent capabilities, Google plugins, and extensions", R.string.settings_section_skills_plugins_title, R.string.settings_section_skills_plugins_subtitle),
    TERMINAL("Terminal", "Font, cursor and colors, and SSH for terminal tabs", R.string.settings_section_terminal_title, R.string.settings_section_terminal_subtitle),
    UBUNTU_CHROOT("Ubuntu chroot", "Status, mounts, shared folders, storage, packages and settings of the rooted Ubuntu", R.string.settings_section_ubuntu_chroot_title, R.string.settings_section_ubuntu_chroot_subtitle),
    /** Not a page: shown in place of a Termux-only page while the Ubuntu chroot is the phone's runtime. */
    TERMUX_ONLY("Termux only", "Works with the Termux environment", R.string.settings_section_termux_only_title, R.string.settings_section_termux_only_subtitle),
    DATA_SECURITY("Data & Security", "Backups, project checkpoints, legacy chat archive & data protection", R.string.settings_section_data_security_title, R.string.settings_section_data_security_subtitle),
    BACKUPS("Backups & Restore", "Backup rootfs environment and AGY chat histories", R.string.settings_section_backups_title, R.string.settings_section_backups_subtitle),
    DATA_PROTECTION("Data Loss Protection", "Uninstall shield & App Info clear data protection", R.string.settings_section_data_protection_title, R.string.settings_section_data_protection_subtitle),
    STORAGE_MANAGEMENT("Space manager", "Storage breakdown, one-click cache cleanup, redundant tools & history", R.string.settings_dialog_open_space_manager_preview, R.string.manage_space_activity_total_app_footprint),
    PROJECT_CHECKPOINTS("Project checkpoints", "Go back to before any chat message: files restored with a preview", R.string.settings_section_project_checkpoints_title, R.string.settings_section_project_checkpoints_subtitle),
    COMMANDS("Commands & Permissions", "Auto-run policy, sandbox mode, and tool approvals", R.string.settings_section_commands_title, R.string.settings_section_commands_subtitle),
    ANTIGRAVITY("Antigravity", "Account & CLI, MCP servers, skills & plugins, commands & permissions", R.string.settings_section_antigravity_title, R.string.settings_section_antigravity_subtitle),
    AGY_CLI("Account & CLI", "Google sign-in, agy version and install, on this device or the server", R.string.settings_section_agy_cli_title, R.string.settings_section_agy_cli_subtitle),
    AGY_CLOUD("Cloud agents", "Antigravity chats on a Google cloud machine (Remote Agents)", R.string.settings_section_agy_cloud_title, R.string.settings_section_agy_cloud_subtitle),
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
    PASEO("Paseo", "Daemon connection, workspaces, providers, models and execution", R.string.settings_section_paseo_title, R.string.settings_section_paseo_subtitle),
    AGENTS("Agents & ACP", "Enable or disable agents and configure ACP runtime modes", R.string.settings_section_agents_title, R.string.settings_section_agents_subtitle),
    GLOBAL_CONTEXT("Global context", "App message prefixes and user-level CLI global instructions (excludes project files)", R.string.settings_section_global_context_title, R.string.settings_section_global_context_subtitle),
    AGENT_MEMORY("Agent memory", "Built-in Memory MCP, native agent memory, knowledge distribution & shared memories", R.string.settings_section_agent_memory_title, R.string.settings_section_agent_memory_subtitle),
    AGENT_HISTORY("Preserved legacy chats", "View, edit or remove preserved legacy chat copies (separate from native sessions)", R.string.settings_section_agent_history_title, R.string.settings_section_agent_history_subtitle),
    SHARED_TOOLS("Components & tools", "Manage versioned dev toolchains mounted into compatible independent Linux sessions", R.string.shared_tools_title, R.string.shared_tools_description),
    GITHUB("GitHub", "Sign in with the GitHub CLI, your repositories and git credentials", R.string.settings_section_github_title, R.string.settings_section_github_subtitle),
    ADB_CONNECT("ADB Connect", "Connect the terminal's adb to this phone over Wireless debugging", R.string.settings_section_adb_connect_title, R.string.settings_section_adb_connect_subtitle),
    ANDROID_AUTOMATION("Android Automation", "Let AI agents see and control this phone", R.string.settings_section_android_automation_title, R.string.settings_section_android_automation_subtitle),
    TERMUX_API("Termux:API", "How termux-api commands are handled", R.string.settings_section_termux_api_title, R.string.settings_section_termux_api_subtitle),
    ABOUT("About", "App version, updates & repository", R.string.settings_section_about_title, R.string.settings_section_about_subtitle);

    /** Where Back goes from this section. */
    val parent: SettingsSection get() = when (this) {
        STEM_RENDERING -> CHAT
        AGY_CLI, AGY_CLOUD, COMMANDS -> ANTIGRAVITY
        MCP, SKILLS_PLUGINS -> ANTIGRAVITY
        CLAUDE_PAGE -> CLAUDE
        OPENCODE_PAGE -> OPENCODE
        CODEX_PAGE -> CODEX
        DSH_PAGE -> DSH
        UBUNTU_CHROOT -> SERVERS
        BACKUPS, PROJECT_CHECKPOINTS, DATA_PROTECTION, STORAGE_MANAGEMENT, AGENT_HISTORY -> DATA_SECURITY
        else -> MAIN
    }
}

/**
 * Pages that require the Termux environment's own tools.
 */
private val TERMUX_ONLY_SECTIONS = setOf(
    SettingsSection.TERMUX_API, SettingsSection.BACKUPS, SettingsSection.GITHUB
)

/** The Ubuntu chroot is this phone's runtime (not server mode): Termux-only pages show a notice instead. */
internal fun chrootRunsPhone(): Boolean =
    !AuthPreferences.currentRemoteMode && ai.antigem.data.local.chroot.ChrootManager.isActiveNow()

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
    agyBackend: AgyChatBackend,
    mcpManager: AgyMcpManager,
    pluginsManager: AgyPluginsManager,
    securityManager: AgySecuritySettingsManager,
    claude: ai.antigem.ui.claude.ClaudeSettingsDeps? = null,
    openCode: ai.antigem.data.agent.opencode.OpenCodeChatBackend? = null,
    codex: ai.antigem.data.agent.codex.CodexChatBackend? = null,
    dsh: ai.antigem.data.agent.dsh.DshChatBackend? = null,
    paseo: ai.antigem.data.agent.paseo.PaseoChatBackend? = null,
    /** Antigravity's status and Google account, for its Account & CLI page (null: Antigravity is off). */
    agyStatus: ai.antigem.ui.agents.AgentStatusEntry? = null,
    enabledAgents: Set<ai.antigem.domain.model.AgentKind> = setOf(ai.antigem.domain.model.AgentKind.AGY),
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
    onInstallLocalTools: () -> Unit = {},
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
    openCodeMcpConversation: ai.antigem.domain.model.Conversation? = null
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
    var runtimeBackRequest by remember { mutableStateOf(0) }
    // The chroot being edited can differ from the one currently in use.
    var chrootManagePath by rememberSaveable { mutableStateOf<String?>(null) }
    var claudePage by rememberSaveable { mutableStateOf(initialClaudePage ?: ai.antigem.ui.claude.ClaudeSettingsPage.ACCOUNT) }
    var openCodePage by rememberSaveable { mutableStateOf(initialOpenCodePage ?: ai.antigem.ui.opencode.OpenCodeSettingsPage.SERVER) }
    var codexPage by rememberSaveable { mutableStateOf(initialCodexPage ?: ai.antigem.ui.codex.CodexSettingsPage.ACCOUNT) }
    var dshPage by rememberSaveable { mutableStateOf(initialDshPage ?: ai.antigem.ui.dsh.DshSettingsPage.ACCOUNT) }
    val entryKey = listOf(entrySection.name, initialClaudePage?.name, initialOpenCodePage?.name, initialCodexPage?.name, initialDshPage?.name)
        .joinToString(separator = "|") { it.orEmpty() }
    var appliedEntry by rememberSaveable { mutableStateOf(entryKey) }

    LaunchedEffect(entryKey, isActive) {
        if (isActive && appliedEntry != entryKey) {
            appliedEntry = entryKey
            currentSection = entrySection
            initialClaudePage?.let { claudePage = it }
            initialOpenCodePage?.let { openCodePage = it }
            initialCodexPage?.let { codexPage = it }
            initialDshPage?.let { dshPage = it }
        }
    }
    val useNativeAgyForSettings = agySettingsUseAcp ?: usesNativeAgySettings()
    LaunchedEffect(enabledAgents, useNativeAgyForSettings) {
        when {
            currentSection == SettingsSection.CLAUDE_PAGE && ai.antigem.domain.model.AgentKind.CLAUDE !in enabledAgents ->
                currentSection = SettingsSection.CLAUDE
            currentSection == SettingsSection.CODEX_PAGE && ai.antigem.domain.model.AgentKind.CODEX !in enabledAgents ->
                currentSection = SettingsSection.CODEX
            currentSection == SettingsSection.OPENCODE_PAGE && ai.antigem.domain.model.AgentKind.OPENCODE !in enabledAgents ->
                currentSection = SettingsSection.OPENCODE
            currentSection == SettingsSection.DSH_PAGE && ai.antigem.domain.model.AgentKind.DSH !in enabledAgents ->
                currentSection = SettingsSection.DSH
        }
        if (ai.antigem.domain.model.AgentKind.AGY in enabledAgents && !useNativeAgyForSettings) {
            securityManager.loadSecurityAndProjectSettings()
        }
    }

    // Hoisted so the main list keeps its position while a sub-section is open
    val mainMenuScrollState = rememberScrollState()
    var selectedAgents by remember(enabledAgents) { mutableStateOf(enabledAgents) }

    // The existing parent contract determines the destinations; only committed Back changes it.
    val sectionStack = remember(currentSection, isActive) {
        if (!isActive) listOf(currentSection)
        else generateSequence(currentSection) { section ->
            section.parent.takeUnless { section == SettingsSection.MAIN }
        }.toList().asReversed()
    }
    val rootBackProgress = rememberAppPredictiveBackProgress(
        enabled = isActive && currentSection == SettingsSection.MAIN,
        holdOffscreenAfterCommit = true
    ) { previewed ->
        if (previewed && onPredictiveDismiss != null) onPredictiveDismiss()
        else onDismiss()
    }

    val canvasBg = dsGroupedCanvasColor()
    val cardBg = dsGroupedCardColor()
    val isDark = isAppInDarkTheme()
    val cardBorder = BorderStroke(
        width = AntiGemDesign.borders.hairline,
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (isDark) 0.55f else 0.22f)
    )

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
                    if (isActive && currentSection != SettingsSection.MAIN) {
                        if (currentSection == SettingsSection.SERVERS) runtimeBackRequest++
                        else currentSection = currentSection.parent
                    }
                },
                modifier = Modifier.fillMaxSize()
            ) { section ->
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(canvasBg)
                        .statusBarsPadding()
                        // All settings pages draw through the gesture area; each scroll container owns the safe bottom inset.
                        .windowInsetsPadding(WindowInsets.imeAnimationTarget)
                ) {
                    val isRoot = section == SettingsSection.MAIN
                    val isClaudePage = section == SettingsSection.CLAUDE_PAGE && claude != null
                    val isOpenCodePage = section == SettingsSection.OPENCODE_PAGE && openCode != null
                    val isCodexPage = section == SettingsSection.CODEX_PAGE && codex != null
                    val isDshPage = section == SettingsSection.DSH_PAGE && dsh != null
                    val headerTitle = when {
                        isClaudePage -> "Claude Code · ${stringResource(claudePage.titleRes)}"
                        isOpenCodePage -> "OpenCode · ${stringResource(openCodePage.titleRes)}"
                        isCodexPage -> "Codex · ${stringResource(codexPage.titleRes)}"
                        isDshPage -> "DeepSeek DSH · ${dshPage.title}"
                        section == SettingsSection.AGENTS -> "自定义 ACP"
                        else -> stringResource(section.titleRes)
                    }
                    val hasOwnHeader = section == SettingsSection.PROJECT_CHECKPOINTS ||
                        (section == SettingsSection.GITHUB && !chrootRunsPhone())
                    if (!hasOwnHeader) {
                        val brandAgent = when (section) {
                            SettingsSection.ANTIGRAVITY, SettingsSection.AGY_CLI, SettingsSection.AGY_CLOUD,
                            SettingsSection.COMMANDS, SettingsSection.MCP, SettingsSection.SKILLS_PLUGINS ->
                                ai.antigem.domain.model.AgentKind.AGY
                            SettingsSection.CODEX, SettingsSection.CODEX_PAGE -> ai.antigem.domain.model.AgentKind.CODEX
                            SettingsSection.OPENCODE, SettingsSection.OPENCODE_PAGE -> ai.antigem.domain.model.AgentKind.OPENCODE
                            SettingsSection.CLAUDE, SettingsSection.CLAUDE_PAGE -> ai.antigem.domain.model.AgentKind.CLAUDE
                            SettingsSection.DSH, SettingsSection.DSH_PAGE -> ai.antigem.domain.model.AgentKind.DSH
                            else -> null
                        }
                        SettingsTopBar(
                            title = headerTitle,
                            onBack = {
                                if (isRoot) onDismiss()
                                else if (section == SettingsSection.SERVERS) runtimeBackRequest++
                                else currentSection = section.parent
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
                            }
                        )
                    }
    
                    DsMaterialHost {
                    Box(Modifier.fillMaxWidth().weight(1f)) {
                    // pages that use the Termux environment's tools: a notice while the Ubuntu chroot runs this phone
                    val termuxOnly = section in TERMUX_ONLY_SECTIONS && chrootRunsPhone()
                    when (if (termuxOnly) SettingsSection.TERMUX_ONLY else section) {
                        SettingsSection.TERMUX_ONLY -> ai.antigem.ui.settings.chroot.TermuxOnlyNotice(
                            stringResource(section.titleRes),
                            cardBg,
                            cardBorder,
                            note = if (section == SettingsSection.BACKUPS) {
                                "Ubuntu chroot 有自己的备份：智能体运行在哪里 → Ubuntu chroot → 管理 → 备份与还原。"
                            } else null
                        ) {
                            currentSection = SettingsSection.SERVERS
                        }

                        SettingsSection.UBUNTU_CHROOT -> ai.antigem.ui.settings.chroot.ChrootManageScreen(
                            path = chrootManagePath,
                            cardBg = cardBg,
                            cardBorder = cardBorder,
                            onOpenTerminal = {
                                onOpenLocalTerminal()
                                onDismiss()
                            },
                            onDeleted = {
                                chrootManagePath = null
                                currentSection = SettingsSection.SERVERS
                            }
                        )

                        SettingsSection.MAIN -> Box(Modifier.fillMaxSize().dsMaterialSource(isActive)) {
                            MainSettingsMenuScreen(
                                authPrefs = authPreferences,
                                cardBg = cardBg,
                                scrollState = mainMenuScrollState,
                                enabledAgents = enabledAgents,
                                onNavigate = { currentSection = it }
                            )
                        }

                        SettingsSection.PASEO -> if (paseo != null) {
                            PaseoSettingsScreen(paseo)
                        } else {
                            Column(
                                Modifier.fillMaxSize().padding(SettingsDesign.PageGutter),
                                verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing),
                            ) {
                                DsHintBanner(
                                    text = "Paseo 服务尚未初始化，请稍后重试或检查当前运行环境。",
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
                            cardBg = cardBg,
                            onNavigate = { currentSection = it }
                        )

                        SettingsSection.EXTENSIONS -> ExtensionsMenuScreen(
                            mcpManager = mcpManager,
                            cardBg = cardBg,
                            claude = claude?.config, codex = codex, openCode = openCode,
                            enabledAgents = enabledAgents,
                            dsh = dsh
                        )

                        SettingsSection.SHARED_TOOLS -> SharedToolsScreen(cardBg)

                        SettingsSection.DATA_SECURITY -> DataAndSecurityMenuScreen(
                            isLocalToolsInstalled = remember(context) { RuntimeEnvironments.observeInstalled(context) }
                                .collectAsState(initial = RuntimeEnvironments.current(context).isInstalled).value,
                            cardBg = cardBg,
                            onNavigate = { currentSection = it }
                        )

                        SettingsSection.SERVERS -> ServersSettingsRoute(
                            authPrefs = authPreferences,
                            agyBackend = agyBackend,
                            cardBg = cardBg,
                            cardBorder = cardBorder,
                            onInstallTermux = onInstallLocalTools,
                            onOpenLocalTerminal = onOpenLocalTerminal,
                            backRequest = runtimeBackRequest,
                            onNavigateBack = { if (currentSection == SettingsSection.SERVERS) currentSection = SettingsSection.SERVERS.parent },
                            onManageChroot = { path ->
                                chrootManagePath = path
                                currentSection = SettingsSection.UBUNTU_CHROOT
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

                        SettingsSection.TERMINAL -> TerminalSettingsScreen(
                            authPrefs = authPreferences,
                            onOpenSshConfig = { currentSection = SettingsSection.SERVERS }
                        )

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
                            selected = selectedAgents,
                            onSelectionChange = { selectedAgents = it },
                            isApplying = isApplyingAgents,
                            onApply = onApplyAgents
                        )

                        SettingsSection.GLOBAL_CONTEXT -> GlobalContextScreen(codex)
                        SettingsSection.AGENT_MEMORY -> AgentMemoryScreen(
                            onOpenHistory = null,
                            onOpenClaudeMemory = if (claude != null && ai.antigem.domain.model.AgentKind.CLAUDE in enabledAgents) ({
                                claudePage = ai.antigem.ui.claude.ClaudeSettingsPage.MEMORY
                                currentSection = SettingsSection.CLAUDE_PAGE
                            }) else null,
                            onOpenCodexMemory = if (codex != null) ({
                                codexPage = ai.antigem.ui.codex.CodexSettingsPage.MEMORY
                                currentSection = SettingsSection.CODEX_PAGE
                            }) else null
                        )
                        SettingsSection.AGENT_HISTORY -> AgentHistoryScreen()
                        SettingsSection.STEM_RENDERING -> StemRenderingScreen()

                        SettingsSection.ANTIGRAVITY -> if (ai.antigem.domain.model.AgentKind.AGY in enabledAgents) {
                            AntigravitySettingsMenu(
                                securityManager = securityManager,
                                mcpManager = mcpManager,
                                cardBg = cardBg,
                                header = {
                                    ai.antigem.ui.agents.AgentHubControlCard(
                                        agent = ai.antigem.domain.model.AgentKind.AGY,
                                        enabled = enabledAgents,
                                        isApplying = isApplyingAgents,
                                        onApply = onApplyAgents
                                    )
                                },
                                onNavigate = { currentSection = it }
                            )
                        } else {
                            Column(
                                Modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState()).navigationBarsPadding().padding(SettingsDesign.PageGutter)
                            ) {
                                ai.antigem.ui.agents.AgentHubControlCard(
                                    agent = ai.antigem.domain.model.AgentKind.AGY,
                                    enabled = enabledAgents,
                                    isApplying = isApplyingAgents,
                                    onApply = onApplyAgents
                                )
                            }
                        }

                        SettingsSection.AGY_CLI -> AgyCliSettingsRoute(
                            agyBackend = agyBackend,
                            agyStatus = agyStatus
                        )

                        SettingsSection.AGY_CLOUD -> Column(
                            Modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState()).navigationBarsPadding().padding(SettingsDesign.PageGutter)
                        ) {
                            ai.antigem.ui.cloud.AgyCloudSettingsCard()
                        }

                        SettingsSection.CLAUDE -> if (ai.antigem.domain.model.AgentKind.CLAUDE in enabledAgents && claude != null) {
                            ai.antigem.ui.claude.ClaudeSettingsGroup(
                                deps = claude,
                                cardBg = cardBg,
                                header = {
                                    ai.antigem.ui.agents.AgentHubControlCard(
                                        agent = ai.antigem.domain.model.AgentKind.CLAUDE,
                                        enabled = enabledAgents,
                                        isApplying = isApplyingAgents,
                                        onApply = onApplyAgents
                                    )
                                }
                            ) { page ->
                                claudePage = page
                                currentSection = SettingsSection.CLAUDE_PAGE
                            }
                        } else {
                            Column(
                                Modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState()).navigationBarsPadding().padding(SettingsDesign.PageGutter)
                            ) {
                                ai.antigem.ui.agents.AgentHubControlCard(
                                    agent = ai.antigem.domain.model.AgentKind.CLAUDE,
                                    enabled = enabledAgents,
                                    isApplying = isApplyingAgents,
                                    onApply = onApplyAgents
                                )
                            }
                        }

                        SettingsSection.OPENCODE -> if (ai.antigem.domain.model.AgentKind.OPENCODE in enabledAgents && openCode != null) {
                            ai.antigem.ui.opencode.OpenCodeSettingsGroup(
                                backend = openCode,
                                cardBg = cardBg,
                                header = {
                                    ai.antigem.ui.agents.AgentHubControlCard(
                                        agent = ai.antigem.domain.model.AgentKind.OPENCODE,
                                        enabled = enabledAgents,
                                        isApplying = isApplyingAgents,
                                        onApply = onApplyAgents
                                    )
                                }
                            ) { page ->
                                openCodePage = page
                                currentSection = SettingsSection.OPENCODE_PAGE
                            }
                        } else {
                            Column(
                                Modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState()).navigationBarsPadding().padding(SettingsDesign.PageGutter)
                            ) {
                                ai.antigem.ui.agents.AgentHubControlCard(
                                    agent = ai.antigem.domain.model.AgentKind.OPENCODE,
                                    enabled = enabledAgents,
                                    isApplying = isApplyingAgents,
                                    onApply = onApplyAgents
                                )
                            }
                        }

                        SettingsSection.CODEX -> if (ai.antigem.domain.model.AgentKind.CODEX in enabledAgents && codex != null) {
                            ai.antigem.ui.codex.CodexSettingsGroup(
                                backend = codex,
                                cardBg = cardBg,
                                header = {
                                    ai.antigem.ui.agents.AgentHubControlCard(
                                        agent = ai.antigem.domain.model.AgentKind.CODEX,
                                        enabled = enabledAgents,
                                        isApplying = isApplyingAgents,
                                        onApply = onApplyAgents
                                    )
                                }
                            ) { page ->
                                codexPage = page
                                currentSection = SettingsSection.CODEX_PAGE
                            }
                        } else {
                            Column(
                                Modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState()).navigationBarsPadding().padding(SettingsDesign.PageGutter)
                            ) {
                                ai.antigem.ui.agents.AgentHubControlCard(
                                    agent = ai.antigem.domain.model.AgentKind.CODEX,
                                    enabled = enabledAgents,
                                    isApplying = isApplyingAgents,
                                    onApply = onApplyAgents
                                )
                            }
                        }

                        SettingsSection.CODEX_PAGE -> if (codex != null && ai.antigem.domain.model.AgentKind.CODEX in enabledAgents) {
                            ai.antigem.ui.codex.CodexSettingsScreen(codex, codexPage, mcpThreadId = codexMcpThreadId)
                        } else {
                            Column(
                                Modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState()).navigationBarsPadding().padding(SettingsDesign.PageGutter)
                            ) {
                                ai.antigem.ui.agents.AgentHubControlCard(
                                    agent = ai.antigem.domain.model.AgentKind.CODEX,
                                    enabled = enabledAgents,
                                    isApplying = isApplyingAgents,
                                    onApply = onApplyAgents
                                )
                            }
                        }

                        SettingsSection.OPENCODE_PAGE -> if (openCode != null && ai.antigem.domain.model.AgentKind.OPENCODE in enabledAgents) {
                            ai.antigem.ui.opencode.OpenCodeSettingsScreen(openCode, openCodePage, mcpConversation = openCodeMcpConversation)
                        } else {
                            Column(
                                Modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState()).navigationBarsPadding().padding(SettingsDesign.PageGutter)
                            ) {
                                ai.antigem.ui.agents.AgentHubControlCard(
                                    agent = ai.antigem.domain.model.AgentKind.OPENCODE,
                                    enabled = enabledAgents,
                                    isApplying = isApplyingAgents,
                                    onApply = onApplyAgents
                                )
                            }
                        }

                        SettingsSection.CLAUDE_PAGE -> if (claude != null && ai.antigem.domain.model.AgentKind.CLAUDE in enabledAgents) {
                            ai.antigem.ui.claude.ClaudeSettingsScreen(claude, claudePage, mcpConversation = claudeMcpConversation) { currentSection = SettingsSection.CLAUDE }
                        } else {
                            Column(
                                Modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState()).navigationBarsPadding().padding(SettingsDesign.PageGutter)
                            ) {
                                ai.antigem.ui.agents.AgentHubControlCard(
                                    agent = ai.antigem.domain.model.AgentKind.CLAUDE,
                                    enabled = enabledAgents,
                                    isApplying = isApplyingAgents,
                                    onApply = onApplyAgents
                                )
                            }
                        }

                        SettingsSection.DSH -> if (ai.antigem.domain.model.AgentKind.DSH in enabledAgents && dsh != null) {
                            ai.antigem.ui.dsh.DshSettingsGroup(
                                backend = dsh,
                                cardBg = cardBg,
                                header = {
                                    ai.antigem.ui.agents.AgentHubControlCard(
                                        agent = ai.antigem.domain.model.AgentKind.DSH,
                                        enabled = enabledAgents,
                                        isApplying = isApplyingAgents,
                                        onApply = onApplyAgents
                                    )
                                }
                            ) { page ->
                                dshPage = page
                                currentSection = SettingsSection.DSH_PAGE
                            }
                        } else {
                            Column(
                                Modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState()).navigationBarsPadding().padding(SettingsDesign.PageGutter)
                            ) {
                                ai.antigem.ui.agents.AgentHubControlCard(
                                    agent = ai.antigem.domain.model.AgentKind.DSH,
                                    enabled = enabledAgents,
                                    isApplying = isApplyingAgents,
                                    onApply = onApplyAgents
                                )
                            }
                        }

                        SettingsSection.DSH_PAGE -> if (dsh != null && ai.antigem.domain.model.AgentKind.DSH in enabledAgents) {
                            ai.antigem.ui.dsh.DshSettingsScreen(dsh, dshPage)
                        } else {
                            Column(
                                Modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState()).navigationBarsPadding().padding(SettingsDesign.PageGutter)
                            ) {
                                ai.antigem.ui.agents.AgentHubControlCard(
                                    agent = ai.antigem.domain.model.AgentKind.DSH,
                                    enabled = enabledAgents,
                                    isApplying = isApplyingAgents,
                                    onApply = onApplyAgents
                                )
                            }
                        }

                        SettingsSection.GITHUB -> GitHubScreen(
                            cardBg = cardBg,
                            onBack = { currentSection = SettingsSection.GITHUB.parent },
                            onOpenProject = { project ->
                                onOpenProject(project)
                                onDismiss()
                            }
                        )

                        SettingsSection.ADB_CONNECT -> AdbConnectScreen(cardBg = cardBg)

                        SettingsSection.ANDROID_AUTOMATION -> AndroidAutomationScreen(
                            cardBg = cardBg,
                            cardBorder = cardBorder,
                            onOpenAdbConnect = { currentSection = SettingsSection.ADB_CONNECT }
                        )

                        SettingsSection.TERMUX_API -> TermuxApiSubScreen(
                            cardBg = cardBg,
                            cardBorder = cardBorder
                        )

                        SettingsSection.ABOUT -> AboutSubScreen(cardBg = cardBg)
                    }
                        if (isRoot) {
                            Box(
                                Modifier.align(Alignment.TopCenter)
                                    .fillMaxWidth()
                                    .height(22.dp)
                                    .dsEdgeMaterial(
                                        base = canvasBg,
                                        edge = DsEdge.Top,
                                        backdrop = isActive,
                                        solidFraction = 0f
                                    )
                            )
                        }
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
