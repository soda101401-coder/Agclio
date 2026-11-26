package ai.antigem.ui.settings

import ai.antigem.theme.AppColors
import ai.antigem.core.resources.R
import ai.antigem.data.agent.agy.AgyChatBackend
import ai.antigem.data.agent.agy.AgyMcpManager
import ai.antigem.data.agent.agy.AgyPluginsManager
import ai.antigem.data.agent.agy.AgySecuritySettingsManager
import ai.antigem.data.daemon.ProjectItem
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.components.bouncyVerticalScroll
import ai.antigem.ui.designsystem.dsGroupedCanvasColor
import ai.antigem.ui.designsystem.dsGroupedCardColor
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import ai.antigem.navigation.AppPageNavDisplay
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
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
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
    THEMES("Themes", "Light, dark and system theme", R.string.settings_section_themes_title, R.string.settings_section_themes_subtitle),
    APPEARANCE("Appearance", "Theme, colors and chat text size", R.string.settings_section_appearance_title, R.string.settings_section_appearance_subtitle),
    CHAT("Chat", "Messages, history, context, memory & commands", R.string.settings_section_chat_title, R.string.settings_section_chat_subtitle),
    NOTIFICATIONS("Notifications & Feedback", "Completion haptics and notification permissions", R.string.settings_section_notifications_title, R.string.settings_section_notifications_subtitle),
    STEM_RENDERING("STEM & diagrams", "Chemistry, graphs, geometry, simulations, circuits and offline Mermaid in chats", R.string.settings_section_stem_rendering_title, R.string.settings_section_stem_rendering_subtitle),
    SERVERS("Where agents run", "This phone (built-in environment or Ubuntu chroot) or your server, and how the app reaches it", R.string.settings_section_servers_title, R.string.settings_section_servers_subtitle),
    EXTENSIONS("Extensions", "Global plugins, MCP servers & skills", R.string.settings_section_extensions_title, R.string.settings_section_extensions_subtitle),
    WEBVIEW_EXTENSIONS("Custom Agclio Plugins", "Install and manage plugins: MCP tools and skills", R.string.settings_section_webview_extensions_title, R.string.settings_section_webview_extensions_subtitle),
    SLASH_COMMANDS("Slash Commands", "Your own / commands and what they expand to", R.string.settings_section_slash_commands_title, R.string.settings_section_slash_commands_subtitle),
    MCP("MCP Servers", "Model Context Protocol tools & integrations", R.string.settings_section_mcp_title, R.string.settings_section_mcp_subtitle),
    SKILLS_PLUGINS("Skills & Plugins", "Agent capabilities, Google plugins, and extensions", R.string.settings_section_skills_plugins_title, R.string.settings_section_skills_plugins_subtitle),
    TERMINAL("Terminal", "Font, cursor and colors, and SSH for terminal tabs", R.string.settings_section_terminal_title, R.string.settings_section_terminal_subtitle),
    UBUNTU_CHROOT("Ubuntu chroot", "Status, mounts, shared folders, storage, packages and settings of the rooted Ubuntu", R.string.settings_section_ubuntu_chroot_title, R.string.settings_section_ubuntu_chroot_subtitle),
    /** Not a page: shown in place of a Termux-only page while the Ubuntu chroot is the phone's runtime. */
    TERMUX_ONLY("Termux only", "Works with the Termux environment", R.string.settings_section_termux_only_title, R.string.settings_section_termux_only_subtitle),
    DATA_SECURITY("Data & Security", "Backups, checkpoints & data protection", R.string.settings_section_data_security_title, R.string.settings_section_data_security_subtitle),
    BACKUPS("Backups & Restore", "Backup rootfs environment and AGY chat histories", R.string.settings_section_backups_title, R.string.settings_section_backups_subtitle),
    DATA_PROTECTION("Data Loss Protection", "Uninstall shield & App Info clear data protection", R.string.settings_section_data_protection_title, R.string.settings_section_data_protection_subtitle),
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
    PASEO("Paseo", "Daemon connection, workspaces, providers, models and execution", R.string.settings_section_paseo_title, R.string.settings_section_paseo_subtitle),
    AGENTS("Agents", "Run Antigravity, Claude Code, OpenCode, Codex or several", R.string.settings_section_agents_title, R.string.settings_section_agents_subtitle),
    AGENTS_ENABLE("启用与停用", "", R.string.settings_section_agents_title, R.string.settings_section_agents_subtitle),
    AGENTS_ACP("ACP 管理", "", R.string.settings_section_agents_title, R.string.settings_section_agents_subtitle),
    MODELS_PROVIDERS("模型与提供商", "", R.string.settings_section_agents_title, R.string.settings_section_agents_subtitle),
    GLOBAL_CONTEXT("Global context", "What every chat is told about this app, and your own instructions", R.string.settings_section_global_context_title, R.string.settings_section_global_context_subtitle),
    AGENT_MEMORY("Agent memory & history", "Memories every agent keeps across chats, and past chats they can look up", R.string.settings_section_agent_memory_title, R.string.settings_section_agent_memory_subtitle),
    AGENT_HISTORY("Saved chats", "The chat history the agents can look up: read, edit or remove it", R.string.settings_section_agent_history_title, R.string.settings_section_agent_history_subtitle),
    DEV_TOOLS("Developer Tools", "GitHub, ADB, automation, REA, Android dev & Termux:API", R.string.settings_section_dev_tools_title, R.string.settings_section_dev_tools_subtitle),
    GITHUB("GitHub", "Sign in with the GitHub CLI, your repositories and git credentials", R.string.settings_section_github_title, R.string.settings_section_github_subtitle),
    ADB_CONNECT("ADB Connect", "Connect the terminal's adb to this phone over Wireless debugging", R.string.settings_section_adb_connect_title, R.string.settings_section_adb_connect_subtitle),
    ANDROID_AUTOMATION("Android Automation", "Let AI agents see and control this phone", R.string.settings_section_android_automation_title, R.string.settings_section_android_automation_subtitle),
    REA("REA · Reverse Engineering", "Let agents analyze APKs, Flutter, React Native and native code", R.string.settings_section_rea_title, R.string.settings_section_rea_subtitle),
    REA_GROUPS("REA Tool Groups", "Which REA tools each REA MCP server shows", R.string.settings_section_rea_groups_title, R.string.settings_section_rea_groups_subtitle),
    ANDROID_DEV("Android Development", "Build Kotlin / Compose, Flutter and React Native apps on this phone", R.string.settings_section_android_dev_title, R.string.settings_section_android_dev_subtitle),
    TERMUX_API("Termux:API", "How termux-api commands are handled", R.string.settings_section_termux_api_title, R.string.settings_section_termux_api_subtitle),
    CHANGELOG("What's new", "Every Agclio version and what changed", R.string.settings_section_changelog_title, R.string.settings_section_changelog_subtitle),
    ABOUT("About", "App version, updates & repository", R.string.settings_section_about_title, R.string.settings_section_about_subtitle);

    /** Where Back goes from this section. */
    val parent: SettingsSection get() = when (this) {
        STEM_RENDERING, SLASH_COMMANDS, GLOBAL_CONTEXT, AGENT_MEMORY -> CHAT
        AGENT_HISTORY -> AGENT_MEMORY
        ANTIGRAVITY, CLAUDE, OPENCODE, CODEX, PASEO, AGENTS_ENABLE, AGENTS_ACP -> AGENTS
        MODELS_PROVIDERS -> MAIN
        AGY_CLI, AGY_CLOUD, COMMANDS -> ANTIGRAVITY
        MCP, SKILLS_PLUGINS, WEBVIEW_EXTENSIONS -> EXTENSIONS
        CLAUDE_PAGE -> CLAUDE
        OPENCODE_PAGE -> OPENCODE
        CODEX_PAGE -> CODEX
        REA_GROUPS -> REA
        UBUNTU_CHROOT -> SERVERS
        GITHUB, ADB_CONNECT, ANDROID_AUTOMATION, REA, ANDROID_DEV, TERMUX_API -> DEV_TOOLS
        BACKUPS, PROJECT_CHECKPOINTS, DATA_SECURITY -> MAIN
        DATA_PROTECTION -> DATA_SECURITY
        CHANGELOG -> ABOUT
        else -> MAIN
    }
}

/**
 * Pages that run the Termux environment's own tools (Termux:API, backups, the GitHub CLI). REA and Android development
 * work in the Ubuntu chroot too (they install into it), so they are not here.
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
    onInstallLocalTools: () -> Unit = {},
    onOpenLocalTerminal: () -> Unit = {},
    /** Opens a project cloned from Settings → GitHub (the dialog closes itself). */
    onOpenProject: (ProjectItem) -> Unit = {},
    onDismiss: () -> Unit,
    isActive: Boolean = true
) {
    ai.antigem.ui.components.SuppressFloatingSwitcher(active = true)
    val entrySection = when {
        initialSection != null -> initialSection
        initialCodexPage != null && codex != null -> SettingsSection.CODEX_PAGE
        initialOpenCodePage != null && openCode != null -> SettingsSection.OPENCODE_PAGE
        initialClaudePage != null && claude != null -> SettingsSection.CLAUDE_PAGE
        else -> SettingsSection.MAIN
    }
    var currentSection by rememberSaveable { mutableStateOf(entrySection) }
    // The chroot being edited can differ from the one currently in use.
    var chrootManagePath by rememberSaveable { mutableStateOf<String?>(null) }
    var claudePage by rememberSaveable { mutableStateOf(initialClaudePage ?: ai.antigem.ui.claude.ClaudeSettingsPage.ACCOUNT) }
    var openCodePage by rememberSaveable { mutableStateOf(initialOpenCodePage ?: ai.antigem.ui.opencode.OpenCodeSettingsPage.SERVER) }
    var codexPage by rememberSaveable { mutableStateOf(initialCodexPage ?: ai.antigem.ui.codex.CodexSettingsPage.ACCOUNT) }
    val entryKey = listOf(entrySection.name, initialClaudePage?.name, initialOpenCodePage?.name, initialCodexPage?.name)
        .joinToString(separator = "|") { it.orEmpty() }
    var appliedEntry by rememberSaveable { mutableStateOf(entryKey) }

    LaunchedEffect(entryKey, isActive) {
        if (isActive && appliedEntry != entryKey) {
            appliedEntry = entryKey
            currentSection = entrySection
            initialClaudePage?.let { claudePage = it }
            initialOpenCodePage?.let { openCodePage = it }
            initialCodexPage?.let { codexPage = it }
        }
    }
    LaunchedEffect(Unit) {
        securityManager.loadSecurityAndProjectSettings()
    }

    // Hoisted so the main list keeps its position while a sub-section is open
    val mainMenuScrollState = rememberScrollState()

    // The existing parent contract determines the destinations; only committed Back changes it.
    val sectionStack = remember(currentSection, isActive) {
        if (!isActive) listOf(currentSection)
        else generateSequence(currentSection) { section ->
            section.parent.takeUnless { section == SettingsSection.MAIN }
        }.toList().asReversed()
    }
    BackHandler(enabled = isActive && currentSection == SettingsSection.MAIN) { onDismiss() }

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
            modifier = Modifier.fillMaxSize(),
            color = canvasBg
        ) {
            AppPageNavDisplay(
                backStack = sectionStack,
                onBack = { if (isActive && currentSection != SettingsSection.MAIN) currentSection = currentSection.parent },
                modifier = Modifier.fillMaxSize()
            ) { section ->
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(canvasBg)
                        .statusBarsPadding()
                        .navigationBarsPadding()
                        .windowInsetsPadding(WindowInsets.imeAnimationTarget)
                ) {
                    val isRoot = section == SettingsSection.MAIN
                    val isClaudePage = section == SettingsSection.CLAUDE_PAGE && claude != null
                    val isOpenCodePage = section == SettingsSection.OPENCODE_PAGE && openCode != null
                    val isCodexPage = section == SettingsSection.CODEX_PAGE && codex != null
                    val headerTitle = when {
                        isClaudePage -> "Claude Code · ${stringResource(claudePage.titleRes)}"
                        isOpenCodePage -> "OpenCode · ${stringResource(openCodePage.titleRes)}"
                        isCodexPage -> "Codex · ${stringResource(codexPage.titleRes)}"
                        section == SettingsSection.AGENTS_ENABLE -> "启用与停用"
                        section == SettingsSection.AGENTS_ACP -> "ACP 管理"
                        section == SettingsSection.MODELS_PROVIDERS -> "模型与提供商"
                        else -> stringResource(section.titleRes)
                    }
                    val hasOwnHeader = section == SettingsSection.PROJECT_CHECKPOINTS ||
                        (section == SettingsSection.GITHUB && !chrootRunsPhone())
                    if (!hasOwnHeader) {
                        SettingsTopBar(
                            title = headerTitle,
                            onBack = {
                                if (isRoot) onDismiss()
                                else currentSection = section.parent
                            },
                            close = isRoot
                        )
                    }
    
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

                        SettingsSection.MAIN -> MainSettingsMenuScreen(
                            authPrefs = authPreferences,
                            agyBackend = agyBackend,
                            mcpManager = mcpManager,
                            cardBg = cardBg,
                            scrollState = mainMenuScrollState,
                            claude = claude,
                            openCode = openCode,
                            codex = codex,
                            paseo = paseo,
                            enabledAgents = enabledAgents,
                            onNavigate = { currentSection = it }
                        )

                        SettingsSection.PASEO -> if (paseo != null) PaseoSettingsScreen(paseo)

                        SettingsSection.THEMES -> ThemesSettingsScreen(
                            authPrefs = authPreferences,
                            cardBg = cardBg,
                            cardBorder = cardBorder
                        )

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

                        SettingsSection.NOTIFICATIONS -> NotificationsSettingsScreen(cardBg = cardBg)

                        SettingsSection.EXTENSIONS -> ExtensionsMenuScreen(
                            mcpManager = mcpManager,
                            cardBg = cardBg,
                            onNavigate = { currentSection = it }
                        )

                        SettingsSection.DEV_TOOLS -> DevToolsMenuScreen(
                            cardBg = cardBg,
                            onNavigate = { currentSection = it }
                        )

                        SettingsSection.DATA_SECURITY -> DataAndSecurityMenuScreen(
                            isLocalToolsInstalled = authPreferences.isLocalToolsInstalled.collectAsState(initial = false).value,
                            cardBg = cardBg,
                            onNavigate = { currentSection = it }
                        )

                        SettingsSection.SERVERS -> ServersSettingsRoute(
                            authPrefs = authPreferences,
                            agyBackend = agyBackend,
                            cardBg = cardBg,
                            cardBorder = cardBorder,
                            onInstallTermux = onInstallLocalTools,
                            onManageChroot = { path ->
                                chrootManagePath = path
                                currentSection = SettingsSection.UBUNTU_CHROOT
                            }
                        )

                        SettingsSection.WEBVIEW_EXTENSIONS -> WebViewExtensionsScreen(
                            onChanged = { mcpManager.refreshMcpServers() }
                        )

                        SettingsSection.SLASH_COMMANDS -> CustomSlashCommandsScreen()

                        SettingsSection.PROJECT_CHECKPOINTS -> ai.antigem.ui.checkpoint.ProjectCheckpointsScreen(
                            onBack = { currentSection = SettingsSection.MAIN }
                        )

                        SettingsSection.MCP -> McpSettingsScreen(
                            mcpManager = mcpManager,
                            cardBg = cardBg,
                            cardBorder = cardBorder,
                            onOpenRea = { currentSection = SettingsSection.REA },
                            onOpenReaGroups = { currentSection = SettingsSection.REA_GROUPS }
                        )

                        SettingsSection.SKILLS_PLUGINS -> SkillsAndPluginsSettingsScreen(
                            pluginsManager = pluginsManager,
                            cardBg = cardBg,
                            cardBorder = cardBorder
                        )

                        SettingsSection.TERMINAL -> TerminalSettingsScreen(
                            authPrefs = authPreferences,
                            onOpenLocalTerminal = onOpenLocalTerminal,
                            onOpenRuntime = { currentSection = SettingsSection.SERVERS }
                        )

                        SettingsSection.BACKUPS -> BackupsSettingsScreen(
                            agyBackend = agyBackend,
                            cardBg = cardBg,
                            cardBorder = cardBorder
                        )

                        SettingsSection.DATA_PROTECTION -> DataProtectionSubScreen(
                            cardBg = cardBg,
                            cardBorder = cardBorder
                        )

                        SettingsSection.COMMANDS -> CommandsSettingsScreen(
                            authPrefs = authPreferences,
                            securityManager = securityManager,
                            cardBg = cardBg,
                            cardBorder = cardBorder
                        )

                        SettingsSection.AGENTS -> ai.antigem.ui.agents.AgentsSettingsPage(
                            enabled = enabledAgents,
                            onOpenAgent = { kind ->
                                currentSection = when (kind) {
                                    ai.antigem.domain.model.AgentKind.AGY -> SettingsSection.ANTIGRAVITY
                                    ai.antigem.domain.model.AgentKind.CLAUDE -> SettingsSection.CLAUDE
                                    ai.antigem.domain.model.AgentKind.OPENCODE -> SettingsSection.OPENCODE
                                    ai.antigem.domain.model.AgentKind.CODEX -> SettingsSection.CODEX
                                }
                            },
                            onOpenEnable = { currentSection = SettingsSection.AGENTS_ENABLE },
                            onOpenAcp = { currentSection = SettingsSection.AGENTS_ACP },
                            paseoRow = if (paseo != null) {
                                val paseoConnected by paseo.connected.collectAsState()
                                SettingsRowItem(
                                    icon = Icons.Outlined.Hub,
                                    tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.86f),
                                    title = "Paseo",
                                    value = if (paseoConnected) "已连接" else "未连接"
                                ) { currentSection = SettingsSection.PASEO }
                            } else null
                        )

                        SettingsSection.AGENTS_ENABLE -> ai.antigem.ui.agents.AgentsEnablePage(
                            enabled = enabledAgents,
                            isApplying = isApplyingAgents,
                            onApply = onApplyAgents
                        )

                        SettingsSection.AGENTS_ACP -> Column(
                            Modifier
                                .fillMaxSize()
                                .bouncyVerticalScroll(rememberScrollState())
                                .padding(SettingsDesign.PageGutter)
                        ) {
                            ai.antigem.ui.agents.AcpSettings(enabledAgents)
                        }

                        SettingsSection.MODELS_PROVIDERS -> ModelsProvidersMenuScreen(
                            enabledAgents = enabledAgents,
                            claude = claude,
                            openCode = openCode,
                            codex = codex,
                            paseo = paseo,
                            cardBg = cardBg,
                            onNavigateSection = { currentSection = it },
                            onOpenClaudePage = { page ->
                                claudePage = page
                                currentSection = SettingsSection.CLAUDE_PAGE
                            },
                            onOpenOpenCodePage = { page ->
                                openCodePage = page
                                currentSection = SettingsSection.OPENCODE_PAGE
                            },
                            onOpenCodexPage = { page ->
                                codexPage = page
                                currentSection = SettingsSection.CODEX_PAGE
                            }
                        )

                        SettingsSection.GLOBAL_CONTEXT -> GlobalContextScreen()
                        SettingsSection.AGENT_MEMORY -> AgentMemoryScreen(
                            onOpenHistory = { currentSection = SettingsSection.AGENT_HISTORY }
                        )
                        SettingsSection.AGENT_HISTORY -> AgentHistoryScreen()
                        SettingsSection.STEM_RENDERING -> StemRenderingScreen()

                        SettingsSection.ANTIGRAVITY -> AntigravitySettingsMenu(
                            authPrefs = authPreferences,
                            mcpManager = mcpManager,
                            pluginsManager = pluginsManager,
                            cardBg = cardBg,
                            onNavigate = { currentSection = it }
                        )

                        SettingsSection.AGY_CLI -> AgyCliSettingsRoute(
                            agyBackend = agyBackend,
                            agyStatus = agyStatus
                        )

                        SettingsSection.AGY_CLOUD -> Column(
                            Modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState()).padding(16.dp)
                        ) {
                            ai.antigem.ui.cloud.AgyCloudSettingsCard()
                        }

                        SettingsSection.CLAUDE -> if (claude != null) {
                            ai.antigem.ui.claude.ClaudeSettingsGroup(claude, cardBg) { page ->
                                claudePage = page
                                currentSection = SettingsSection.CLAUDE_PAGE
                            }
                        }

                        SettingsSection.OPENCODE -> if (openCode != null) {
                            ai.antigem.ui.opencode.OpenCodeSettingsGroup(openCode, cardBg) { page ->
                                openCodePage = page
                                currentSection = SettingsSection.OPENCODE_PAGE
                            }
                        }

                        SettingsSection.CODEX -> if (codex != null) {
                            ai.antigem.ui.codex.CodexSettingsGroup(codex, cardBg) { page ->
                                codexPage = page
                                currentSection = SettingsSection.CODEX_PAGE
                            }
                        }

                        SettingsSection.CODEX_PAGE -> if (codex != null) {
                            ai.antigem.ui.codex.CodexSettingsScreen(
                                codex,
                                codexPage,
                                onOpenRea = { currentSection = SettingsSection.REA },
                                onOpenReaGroups = { currentSection = SettingsSection.REA_GROUPS }
                            )
                        }

                        SettingsSection.OPENCODE_PAGE -> if (openCode != null) {
                            ai.antigem.ui.opencode.OpenCodeSettingsScreen(
                                openCode,
                                openCodePage,
                                onOpenRea = { currentSection = SettingsSection.REA },
                                onOpenReaGroups = { currentSection = SettingsSection.REA_GROUPS }
                            )
                        }

                        SettingsSection.CLAUDE_PAGE -> if (claude != null) {
                            ai.antigem.ui.claude.ClaudeSettingsScreen(
                                claude,
                                claudePage,
                                onOpenRea = { currentSection = SettingsSection.REA },
                                onOpenReaGroups = { currentSection = SettingsSection.REA_GROUPS }
                            ) { currentSection = SettingsSection.CLAUDE }
                        }

                        SettingsSection.GITHUB -> GitHubScreen(
                            cardBg = cardBg,
                            cardBorder = cardBorder,
                            onBack = { currentSection = SettingsSection.DEV_TOOLS },
                            onOpenProject = { project ->
                                onOpenProject(project)
                                onDismiss()
                            }
                        )

                        SettingsSection.ADB_CONNECT -> AdbConnectScreen(
                            cardBg = cardBg,
                            cardBorder = cardBorder
                        )

                        SettingsSection.ANDROID_AUTOMATION -> AndroidAutomationScreen(
                            cardBg = cardBg,
                            cardBorder = cardBorder,
                            onOpenAdbConnect = { currentSection = SettingsSection.ADB_CONNECT }
                        )

                        SettingsSection.TERMUX_API -> TermuxApiSubScreen(
                            cardBg = cardBg,
                            cardBorder = cardBorder
                        )

                        SettingsSection.REA -> ReaScreen(
                            cardBg = cardBg,
                            cardBorder = cardBorder,
                            onOpenGroups = { currentSection = SettingsSection.REA_GROUPS },
                            onOpenAdbConnect = { currentSection = SettingsSection.ADB_CONNECT },
                            onOpenPlugins = { currentSection = SettingsSection.WEBVIEW_EXTENSIONS }
                        )

                        SettingsSection.ANDROID_DEV -> AndroidDevScreen(
                            cardBg = cardBg,
                            cardBorder = cardBorder,
                            onOpenAdbConnect = { currentSection = SettingsSection.ADB_CONNECT },
                            onOpenPlugins = { currentSection = SettingsSection.WEBVIEW_EXTENSIONS }
                        )

                        SettingsSection.REA_GROUPS -> ReaGroupsScreen(
                            cardBg = cardBg,
                            cardBorder = cardBorder,
                            onOpenRea = { currentSection = SettingsSection.REA }
                        )

                        SettingsSection.ABOUT -> AboutSubScreen(
                            cardBg = cardBg,
                            cardBorder = cardBorder
                        )

                        SettingsSection.CHANGELOG -> ai.antigem.ui.components.CodeBlockHooks.changelogScreen?.invoke(
                            cardBg,
                            cardBorder
                        )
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
    var open by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(title, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Box {
            TextButton(onClick = { open = true }) { Text(label(selected)) }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                values.forEach { value ->
                    DropdownMenuItem(
                        text = { Text(label(value)) },
                        onClick = {
                            open = false
                            onSelect(value)
                        }
                    )
                }
            }
        }
    }
}
