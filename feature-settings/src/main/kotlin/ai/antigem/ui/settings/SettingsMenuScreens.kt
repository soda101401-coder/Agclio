@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package ai.antigem.ui.settings


import androidx.annotation.StringRes
import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalResources
import ai.antigem.ui.components.bouncyVerticalScroll
import ai.antigem.ui.components.ClaudeAccent
import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import ai.antigem.theme.isAppInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ModelQuota
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.local.LocalEnvironmentManager
import ai.antigem.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ai.antigem.data.updater.AppUpdateManager
import ai.antigem.data.updater.AppUpdateInfo
import ai.antigem.ui.updater.AppUpdateDialog
import ai.antigem.data.local.LocalServerManager
import android.app.DownloadManager
import android.widget.Toast
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import android.util.Log
import ai.antigem.data.admin.AntiGemDeviceAdminReceiver
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipFile
import org.json.JSONObject
import org.json.JSONArray
import ai.antigem.data.daemon.ProjectItem
import ai.antigem.data.daemon.IdeDaemonManager
import ai.antigem.data.daemon.IdeApiClient


/**
 * Settings → Main Menu: collects only its own summary badges from [AuthPreferences],
 * [ai.antigem.data.agent.agy.AgyChatBackend], and [ai.antigem.data.agent.agy.AgyMcpManager].
 */
@Composable
internal fun MainSettingsMenuScreen(
    authPrefs: AuthPreferences,
    agyBackend: ai.antigem.data.agent.agy.AgyChatBackend,
    mcpManager: ai.antigem.data.agent.agy.AgyMcpManager,
    cardBg: Color,
    scrollState: androidx.compose.foundation.ScrollState,
    claude: ai.antigem.ui.claude.ClaudeSettingsDeps? = null,
    openCode: ai.antigem.data.agent.opencode.OpenCodeChatBackend? = null,
    codex: ai.antigem.data.agent.codex.CodexChatBackend? = null,
    paseo: ai.antigem.data.agent.paseo.PaseoChatBackend? = null,
    enabledAgents: Set<ai.antigem.domain.model.AgentKind> = setOf(ai.antigem.domain.model.AgentKind.AGY),
    onNavigate: (SettingsSection) -> Unit
) {
    val themeMode by authPrefs.themeMode.collectAsState(initial = authPrefs.getThemeModeSync())
    val isServerOnline by agyBackend.isServerOnline.collectAsState()
    val isBridgeOnline by agyBackend.isBridgeOnline.collectAsState()
    val useSshTerminal by authPrefs.useSshTerminal.collectAsState(initial = false)
    val isLocalToolsInstalled by authPrefs.isLocalToolsInstalled.collectAsState(initial = false)

    MainSettingsMenu(
        themeMode = themeMode,
        isServerOnline = isServerOnline == true,
        isBridgeOnline = isBridgeOnline == true,
        useSshTerminal = useSshTerminal,
        mcpManager = mcpManager,
        isLocalToolsInstalled = isLocalToolsInstalled,
        cardBg = cardBg,
        scrollState = scrollState,
        claude = claude,
        openCode = openCode,
        codex = codex,
        paseo = paseo,
        enabledAgents = enabledAgents,
        onNavigate = onNavigate
    )
}

/**
 * Settings → Where agents run (Servers): connects [ServersSubScreen] directly to
 * [AuthPreferences] and [ai.antigem.data.agent.agy.AgyChatBackend].
 */
@Composable
internal fun ServersSettingsRoute(
    authPrefs: AuthPreferences,
    agyBackend: ai.antigem.data.agent.agy.AgyChatBackend,
    cardBg: Color,
    cardBorder: BorderStroke,
    onInstallTermux: () -> Unit,
    onManageChroot: (String?) -> Unit
) {
    val agyHubUrl by authPrefs.agyHubUrl.collectAsState(initial = AuthPreferences.currentHubUrl)
    val agyBridgeHttpUrl by authPrefs.agyBridgeHttpUrl.collectAsState(initial = AuthPreferences.currentBridgeHttpUrl)
    val isServerOnline by agyBackend.isServerOnline.collectAsState()
    val isBridgeOnline by agyBackend.isBridgeOnline.collectAsState()

    ServersSubScreen(
        currentHubUrl = agyHubUrl,
        currentBridgeUrl = agyBridgeHttpUrl,
        isServerOnline = isServerOnline == true,
        isBridgeOnline = isBridgeOnline == true,
        cardBg = cardBg,
        cardBorder = cardBorder,
        onSaveServerUrls = { hubUrl, bridgeUrl ->
            settingsWriteScope.launch {
                if (hubUrl.isNotBlank()) {
                    authPrefs.saveAgyHubUrl(hubUrl.trim())
                    agyBackend.agyHubClient.clearCsrfToken()
                }
                if (bridgeUrl.isNotBlank()) {
                    authPrefs.saveAgyBridgeHttpUrl(bridgeUrl.trim())
                }
            }
        },
        onInstallTermux = onInstallTermux,
        onManageChroot = onManageChroot
    )
}

/**
 * Settings → Antigravity → Account & CLI: reads auth status directly from [ai.antigem.data.agent.agy.AgyChatBackend].
 */
@Composable
internal fun AgyCliSettingsRoute(
    agyBackend: ai.antigem.data.agent.agy.AgyChatBackend,
    agyStatus: ai.antigem.ui.agents.AgentStatusEntry?
) {
    val agyAuth by agyBackend.agyAuthInfo.collectAsState()
    Column(
        Modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        ai.antigem.ui.agents.AgyCliCard()
        ai.antigem.ui.agents.AgyAccountCard(
            agyStatus,
            agyAuth,
            onSignOut = { agyBackend.logoutFromAgyHub() },
            onCancelSignIn = { agyBackend.cancelAgyLogin() }
        )
        ai.antigem.ui.agents.AgyAccountsCard(agyStatus, agyAuth)
    }
}

/**
 * The main settings page: rounded groups of rows (no group titles, no descriptions), like a phone's settings app.
 * Antigravity and Claude Code are one row each that open their own page.
 */
@Composable
private fun MainSettingsMenu(
    themeMode: String,
    isServerOnline: Boolean,
    isBridgeOnline: Boolean,
    useSshTerminal: Boolean,
    mcpManager: ai.antigem.data.agent.agy.AgyMcpManager,
    isLocalToolsInstalled: Boolean = false,
    cardBg: Color,
    scrollState: androidx.compose.foundation.ScrollState,
    claude: ai.antigem.ui.claude.ClaudeSettingsDeps? = null,
    openCode: ai.antigem.data.agent.opencode.OpenCodeChatBackend? = null,
    codex: ai.antigem.data.agent.codex.CodexChatBackend? = null,
    paseo: ai.antigem.data.agent.paseo.PaseoChatBackend? = null,
    enabledAgents: Set<ai.antigem.domain.model.AgentKind> = setOf(ai.antigem.domain.model.AgentKind.AGY),
    onNavigate: (SettingsSection) -> Unit
) {
    val mcpServers by mcpManager.mcpServers.collectAsState()
    val c = ai.antigem.theme.AppColors
    val resources = LocalResources.current
    fun row(section: SettingsSection, icon: ImageVector, tint: Color, value: String? = null, valueColor: Color? = null) =
        SettingsRowItem(icon, tint, resources.getString(section.titleRes), value, valueColor) { onNavigate(section) }

    val (serverValue, serverColor) = when {
        isServerOnline && isBridgeOnline -> stringResource(R.string.settings_online) to QuotaGreen
        isServerOnline || isBridgeOnline -> stringResource(R.string.settings_partial_connection) to c.warning
        else -> stringResource(R.string.settings_offline) to c.danger
    }
    val agyOn = ai.antigem.domain.model.AgentKind.AGY in enabledAgents
    val claudeOn = ai.antigem.domain.model.AgentKind.CLAUDE in enabledAgents
    val openCodeOn = ai.antigem.domain.model.AgentKind.OPENCODE in enabledAgents
    val codexOn = ai.antigem.domain.model.AgentKind.CODEX in enabledAgents
    val activeMcp = mcpServers.count { it.isEnabled }

    SettingsRowList(
        scrollState = scrollState,
        cardBg = cardBg,
        groups = listOf(
            listOf(
                row(SettingsSection.THEMES, Icons.Outlined.Palette, c.accentPink, ai.antigem.theme.ThemeManager.current.name),
                row(SettingsSection.APPEARANCE, Icons.Outlined.Tune, c.accentIndigo),
                row(SettingsSection.CHAT, Icons.Outlined.ChatBubbleOutline, c.accentAlt),
                row(SettingsSection.NOTIFICATIONS, Icons.Outlined.NotificationsNone, c.warning)
            ),
            listOf(
                row(SettingsSection.AGENTS, Icons.Outlined.SmartToy, MaterialTheme.colorScheme.primary, when {
                    enabledAgents.size == ai.antigem.domain.model.AgentKind.entries.size -> stringResource(R.string.settings_all_agents)
                    enabledAgents.size >= 3 -> stringResource(R.string.settings_agent_count, enabledAgents.size)
                    enabledAgents.size == 2 -> ai.antigem.domain.model.AgentKind.entries.filter { it in enabledAgents }
                        .joinToString(" + ") {
                            when (it) {
                                ai.antigem.domain.model.AgentKind.AGY -> "AGY"
                                ai.antigem.domain.model.AgentKind.CLAUDE -> "Claude"
                                ai.antigem.domain.model.AgentKind.OPENCODE -> "OpenCode"
                                ai.antigem.domain.model.AgentKind.CODEX -> "Codex"
                            }
                        }
                    claudeOn -> "Claude Code"
                    openCodeOn -> "OpenCode"
                    codexOn -> "Codex"
                    else -> "Antigravity"
                }),
                row(
                    SettingsSection.SERVERS,
                    Icons.Outlined.Dns,
                    c.info,
                    when {
                        ai.antigem.data.preferences.AuthPreferences.currentRemoteMode -> "Server"
                        ai.antigem.data.local.chroot.ChrootManager.isActiveNow() -> "Ubuntu chroot"
                        else -> "AntiGem"
                    } + if (serverColor == QuotaGreen) "" else " · $serverValue",
                    serverColor
                ),
                row(
                    SettingsSection.EXTENSIONS,
                    Icons.Outlined.Extension,
                    c.accentAlt,
                    if (activeMcp > 0) "$activeMcp MCP" else null
                ),
                row(
                    SettingsSection.TERMINAL,
                    Icons.Outlined.Terminal,
                    c.accentIndigo,
                    if (useSshTerminal || ai.antigem.data.preferences.AuthPreferences.currentRemoteMode) "SSH" else stringResource(R.string.settings_local)
                )
            ),
            listOf(
                row(SettingsSection.DEV_TOOLS, Icons.Outlined.Build, c.accentTeal),
                row(SettingsSection.DATA_SECURITY, Icons.Outlined.Security, c.success)
            ),
            listOf(
                row(SettingsSection.ABOUT, Icons.Outlined.Info, c.accentAlt, "v${ai.antigem.data.preferences.AppBuildConfig.versionName}")
            )
        )
    )
}

/** Agent 专属设置入口（仅在 Agent 设置页内按启用状态动态展示）。 */
@Composable
internal fun AgentProvidersMenu(
    enabledAgents: Set<ai.antigem.domain.model.AgentKind>,
    mcpManager: ai.antigem.data.agent.agy.AgyMcpManager,
    claude: ai.antigem.ui.claude.ClaudeSettingsDeps? = null,
    openCode: ai.antigem.data.agent.opencode.OpenCodeChatBackend? = null,
    codex: ai.antigem.data.agent.codex.CodexChatBackend? = null,
    paseo: ai.antigem.data.agent.paseo.PaseoChatBackend? = null,
    cardBg: Color,
    onNavigate: (SettingsSection) -> Unit
) {
    val mcpServers by mcpManager.mcpServers.collectAsState()
    val agyOn = ai.antigem.domain.model.AgentKind.AGY in enabledAgents
    val claudeOn = ai.antigem.domain.model.AgentKind.CLAUDE in enabledAgents
    val openCodeOn = ai.antigem.domain.model.AgentKind.OPENCODE in enabledAgents
    val openCodeState = openCode?.state?.collectAsState()?.value
    val codexOn = ai.antigem.domain.model.AgentKind.CODEX in enabledAgents
    val codexState = codex?.state?.collectAsState()?.value
    val c = AppColors
    val resources = LocalResources.current
    val activeMcp = mcpServers.count { it.isEnabled }

    var claudeValue: String? = null
    var claudeColor: Color? = null
    if (claude != null && claudeOn) {
        val status by claude.account.status.collectAsState()
        val state by claude.account.state.collectAsState()
        LaunchedEffect(Unit) { if (status == null) claude.account.refreshStatus() }
        claudeValue = when (state) {
            ai.antigem.data.agent.claude.ClaudeStatus.READY ->
                status?.auth?.subscriptionType?.let { ai.antigem.ui.agents.claudePlanLabel(it) } ?: stringResource(R.string.claude_settings_screen_signed_in)
            ai.antigem.data.agent.claude.ClaudeStatus.SIGNED_OUT -> stringResource(R.string.settings_signed_out)
            else -> state.label
        }
        claudeColor = state.dotColor
    }

    fun agentRow(
        section: SettingsSection,
        icon: ImageVector,
        tint: Color,
        value: String? = null,
        valueColor: Color? = null,
        brandMark: ai.antigem.ui.components.BrandMarkSpec? = null
    ) = SettingsRowItem(
        icon, tint, resources.getString(section.titleRes), value, valueColor,
        brandMark = brandMark,
        useBrandTint = section != SettingsSection.PASEO
    ) { onNavigate(section) }

    val rows = listOfNotNull(
        if (agyOn) agentRow(
            SettingsSection.ANTIGRAVITY, Icons.Outlined.RocketLaunch, AppColors.info,
            if (activeMcp > 0) "$activeMcp MCP" else null,
            brandMark = ai.antigem.ui.components.BrandMarks.forAgent(ai.antigem.domain.model.AgentKind.AGY)
        ) else null,
        if (claude != null && claudeOn) agentRow(
            SettingsSection.CLAUDE, Icons.Outlined.AutoAwesome, ClaudeAccent, claudeValue, claudeColor,
            brandMark = ai.antigem.ui.components.BrandMarks.forAgent(ai.antigem.domain.model.AgentKind.CLAUDE)
        ) else null,
        if (openCode != null && openCodeOn) agentRow(
            SettingsSection.OPENCODE, Icons.Outlined.Code, ai.antigem.ui.components.OpenCodeAccent, openCodeState?.label,
            if (openCodeState == ai.antigem.data.agent.opencode.OpenCodeState.READY) QuotaGreen else c.warning,
            brandMark = ai.antigem.ui.components.BrandMarks.forAgent(ai.antigem.domain.model.AgentKind.OPENCODE)
        ) else null,
        if (codex != null && codexOn) agentRow(
            SettingsSection.CODEX, Icons.Outlined.Terminal, ai.antigem.ui.components.CodexAccent, codexState?.label,
            if (codexState == ai.antigem.data.agent.codex.CodexState.READY) QuotaGreen else c.warning,
            brandMark = ai.antigem.ui.components.BrandMarks.forAgent(ai.antigem.domain.model.AgentKind.CODEX)
        ) else null,
        if (paseo != null) agentRow(SettingsSection.PASEO, Icons.Outlined.Hub, c.accentTeal,
            paseo.diagnostic.collectAsState().value?.let { if (it.daemonOnline) "在线" else "离线" }) else null
    )
    if (rows.isNotEmpty()) {
        SettingsRowGroup(items = rows, cardBg = cardBg)
    }
}

/** Antigravity's own page: its MCP servers, skills & plugins, and commands & permissions. */
@Composable
internal fun AntigravitySettingsMenu(
    authPrefs: AuthPreferences,
    mcpManager: ai.antigem.data.agent.agy.AgyMcpManager,
    pluginsManager: ai.antigem.data.agent.agy.AgyPluginsManager,
    cardBg: Color,
    onNavigate: (SettingsSection) -> Unit
) {
    val commandAutoExecutionPolicy by authPrefs.commandAutoExecutionPolicy.collectAsState(
        initial = "CASCADE_COMMANDS_AUTO_EXECUTION_EAGER"
    )
    val mcpServers by mcpManager.mcpServers.collectAsState()
    val allSkills by pluginsManager.allSkills.collectAsState()
    val installedPlugins by pluginsManager.installedPlugins.collectAsState()
    val c = ai.antigem.theme.AppColors
    val activeMcp = mcpServers.count { it.isEnabled }
    val (mcpValue, mcpColor) = when {
        mcpServers.isEmpty() -> stringResource(R.string.claude_providers_page_none) to null
        activeMcp > 0 -> stringResource(R.string.settings_active_count, activeMcp) to QuotaGreen
        else -> stringResource(R.string.open_code_providers_page_all_off) to c.warning
    }
    val (policyValue, policyColor) = when {
        commandAutoExecutionPolicy.contains("EAGER", ignoreCase = true) -> stringResource(R.string.settings_auto_run) to QuotaGreen
        commandAutoExecutionPolicy.contains("AUTO", ignoreCase = true) -> stringResource(R.string.settings_smart_safety) to c.accentTeal
        else -> stringResource(R.string.settings_ask_first) to c.warning
    }
    // the CLI row shows the installed version (like Claude Code's Account & CLI row)
    val cli by ai.antigem.data.remote.BridgeInfo.agyCli.collectAsState()
    LaunchedEffect(Unit) { if (cli == null) ai.antigem.data.remote.BridgeInfo.refreshAgyCli() }
    val (cliValue, cliColor) = when {
        cli == null -> null to null
        cli!!.installed -> cli!!.version.ifBlank { stringResource(R.string.claude_settings_screen_installed) } to QuotaGreen
        else -> stringResource(R.string.android_dev_screen_not_installed) to c.warning
    }
    val cloudOn by ai.antigem.data.agent.agy.AgyCloud.enabled.collectAsState()
    SettingsRowList(
        cardBg = cardBg,
        groups = listOf(
            listOf(
                SettingsRowItem(Icons.Outlined.Terminal, AppColors.info, stringResource(SettingsSection.AGY_CLI.titleRes), cliValue, cliColor) { onNavigate(SettingsSection.AGY_CLI) },
                SettingsRowItem(Icons.Outlined.Cloud, AppColors.info, stringResource(SettingsSection.AGY_CLOUD.titleRes),
                    if (cloudOn) stringResource(R.string.settings_on) else stringResource(R.string.settings_off), if (cloudOn) QuotaGreen else null) { onNavigate(SettingsSection.AGY_CLOUD) }
            ),
            listOf(
                SettingsRowItem(Icons.Outlined.Hub, AppColors.info, stringResource(SettingsSection.MCP.titleRes), mcpValue, mcpColor) { onNavigate(SettingsSection.MCP) },
                SettingsRowItem(Icons.Outlined.AutoAwesome, c.accentAlt, stringResource(SettingsSection.SKILLS_PLUGINS.titleRes),
                    stringResource(R.string.settings_skill_plugin_count, allSkills.size, installedPlugins.size)) { onNavigate(SettingsSection.SKILLS_PLUGINS) },
                SettingsRowItem(Icons.Outlined.Security, c.warning, stringResource(SettingsSection.COMMANDS.titleRes), policyValue, policyColor) { onNavigate(SettingsSection.COMMANDS) }
            )
        )
    )
}

/** The GitHub row, with the sign-in state. */
@Composable
internal fun rememberGitHubRow(onNavigate: (SettingsSection) -> Unit): SettingsRowItem? {
    val context = LocalContext.current
    LaunchedEffect(Unit) {
        ai.antigem.data.github.GitHubManager.init(context)
        ai.antigem.data.github.GitHubManager.refreshIfStale()
    }
    val gh by ai.antigem.data.github.GitHubManager.state.collectAsState()
    val c = ai.antigem.theme.AppColors
    val (value, color) = when {
        gh.signedIn -> (gh.account?.login ?: stringResource(R.string.claude_settings_screen_signed_in)) to QuotaGreen
        gh.ghInstalled == false -> stringResource(R.string.android_dev_screen_not_installed) to c.warning
        gh.ghInstalled == true -> stringResource(R.string.settings_signed_out) to null
        else -> null to null
    }
    return SettingsRowItem(
        Icons.Outlined.AccountTree,
        c.accentAlt,
        stringResource(SettingsSection.GITHUB.titleRes),
        value,
        color,
        brandMark = ai.antigem.ui.components.BrandMarks.forProvider("github", "GitHub")
    ) {
        onNavigate(SettingsSection.GITHUB)
    }
}

/** The REA row of the main settings page, with the setup state. */
@Composable
internal fun rememberReaRow(onNavigate: (SettingsSection) -> Unit): SettingsRowItem? {
    val context = LocalContext.current
    LaunchedEffect(Unit) {
        ai.antigem.data.rea.ReaManager.init(context)
        ai.antigem.data.rea.ReaManager.refresh()
    }
    val rea by ai.antigem.data.rea.ReaManager.state.collectAsState()
    val c = ai.antigem.theme.AppColors
    val (value, color) = when {
        rea.busy -> stringResource(R.string.claude_settings_screen_installing) to c.info
        rea.usable && rea.requiredDone -> (rea.reaVersion?.let { "v$it" } ?: stringResource(R.string.android_dev_screen_ready)) to QuotaGreen
        rea.installed.isNotEmpty() -> stringResource(R.string.android_dev_screen_partly_set_up) to c.warning
        else -> null to null
    }
    return SettingsRowItem(Icons.Outlined.BugReport, c.accentPink, stringResource(SettingsSection.REA.titleRes), value, color) {
        onNavigate(SettingsSection.REA)
    }
}

/** The Android Development row of the main settings page, with the setup state. */
@Composable
internal fun rememberAndroidDevRow(onNavigate: (SettingsSection) -> Unit): SettingsRowItem? {
    // its setup (arm64 aapt2, rebuilt NDK, qemu for x86-only tools) is for arm64 phones only: hidden in the x86_64 build
    if (ai.antigem.data.preferences.AppBuildConfig.targetAbi == "x86_64") return null
    val context = LocalContext.current
    LaunchedEffect(Unit) {
        ai.antigem.data.androiddev.AndroidDevManager.init(context)
        ai.antigem.data.androiddev.AndroidDevManager.refresh()
    }
    val dev by ai.antigem.data.androiddev.AndroidDevManager.state.collectAsState()
    val c = ai.antigem.theme.AppColors
    val (value, color) = when {
        dev.busy -> stringResource(R.string.claude_settings_screen_working) to c.info
        dev.anyReady -> ai.antigem.data.androiddev.AndroidDevManager.Framework.entries.filter { dev.ready(it) }
            .joinToString(" · ") { when (it) {
                ai.antigem.data.androiddev.AndroidDevManager.Framework.KOTLIN -> "Kotlin"
                ai.antigem.data.androiddev.AndroidDevManager.Framework.FLUTTER -> "Flutter"
                ai.antigem.data.androiddev.AndroidDevManager.Framework.REACT_NATIVE -> "RN"
            } } to QuotaGreen
        dev.installed.any { it == ai.antigem.data.androiddev.AndroidDevManager.Component.SDK || it == ai.antigem.data.androiddev.AndroidDevManager.Component.LAUNCHER } -> stringResource(R.string.android_dev_screen_partly_set_up) to c.warning
        else -> null to null
    }
    return SettingsRowItem(Icons.Outlined.Android, c.success, stringResource(SettingsSection.ANDROID_DEV.titleRes), value, color) {
        onNavigate(SettingsSection.ANDROID_DEV)
    }
}

/** The ADB Connect and Android Automation rows of the main settings page, with their live state. */
internal class DeviceToolRows(val adb: SettingsRowItem, val automation: SettingsRowItem)

@Composable
internal fun rememberDeviceToolRows(onNavigate: (SettingsSection) -> Unit): DeviceToolRows {
    val context = LocalContext.current
    LaunchedEffect(Unit) {
        ai.antigem.data.adb.AdbConnectManager.init(context)
        ai.antigem.data.adb.AdbConnectManager.refresh()
    }
    val adb by ai.antigem.data.adb.AdbConnectManager.state.collectAsState()
    val connected = adb.connectedDevice
    var automationAllowed by remember { mutableStateOf(ai.antigem.data.automation.AndroidAutomation.isServiceRunning()) }
    LaunchedEffect(Unit) {
        while (true) {
            automationAllowed = ai.antigem.data.automation.AndroidAutomation.isServiceRunning()
            delay(1000)
        }
    }
    val c = ai.antigem.theme.AppColors
    return DeviceToolRows(
        adb = SettingsRowItem(
            Icons.Outlined.PhonelinkSetup, c.accentTeal, stringResource(SettingsSection.ADB_CONNECT.titleRes),
            when {
                connected != null -> stringResource(R.string.connection_status_connected)
                adb.adbInstalled == false -> stringResource(R.string.android_dev_screen_not_installed)
                else -> null
            },
            if (connected != null) QuotaGreen else if (adb.adbInstalled == false) c.warning else null
        ) { onNavigate(SettingsSection.ADB_CONNECT) },
        automation = SettingsRowItem(
            Icons.Outlined.TouchApp, c.accentAlt, stringResource(SettingsSection.ANDROID_AUTOMATION.titleRes),
            if (automationAllowed) stringResource(R.string.app_permissions_dialog_allowed) else stringResource(R.string.settings_off), if (automationAllowed) QuotaGreen else null
        ) { onNavigate(SettingsSection.ANDROID_AUTOMATION) }
    )
}

/**
 * Settings → Termux Support → Termux:API: how termux-api commands are handled, by AntiGem's built-in
 * handlers or by the external Termux:API companion app (it shares AntiGem's UID).
 */
@Composable
internal fun TermuxApiSubScreen(cardBg: Color, cardBorder: BorderStroke) {
    val context = LocalContext.current
    val env = ai.antigem.data.local.LocalEnvironmentManager
    val scope = rememberCoroutineScope()
    var mode by remember { mutableStateOf(env.getTermuxApiProvider(context)) }
    var activeCommandExecution by remember { mutableStateOf<Pair<String, String>?>(null) }
    // both can change outside this page (an install in the terminal, the app installed from its APK): re-checked
    var packageInstalled by remember { mutableStateOf(env.isTermuxApiPackageInstalled(context)) }
    var appInstalled by remember { mutableStateOf(env.isTermuxApiAppInstalled(context)) }
    LaunchedEffect(activeCommandExecution) {
        while (true) {
            packageInstalled = withContext(Dispatchers.IO) { env.isTermuxApiPackageInstalled(context) }
            val nowInstalled = withContext(Dispatchers.IO) { env.isTermuxApiAppInstalled(context) }
            if (nowInstalled != appInstalled) {
                appInstalled = nowInstalled
                // the dispatcher says whether the app is installed: rewritten now, not only at the next start
                withContext(Dispatchers.IO) { env.ensureTermuxApiDispatcher(context) }
            }
            delay(2000)
        }
    }
    val apiApp = env.termuxApiAppPackage(context)

    fun choose(newMode: String) {
        if (mode == newMode) return
        mode = newMode
        scope.launch(Dispatchers.IO) { env.setTermuxApiProvider(context, newMode) }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .bouncyVerticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp),
            colors = CardDefaults.cardColors(containerColor = cardBg),
            border = cardBorder
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = stringResource(R.string.settings_dialog_who_handles_the_termux_commands_termux_toast),
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                TermuxApiModeOption(
                    selected = mode == env.TERMUX_API_PROVIDER_BUILTIN,
                    title = stringResource(R.string.custom_slash_commands_screen_built_in),
                    tag = stringResource(R.string.settings_termux_no_app),
                    description = stringResource(R.string.settings_termux_builtin_desc),
                    enabled = true,
                    onClick = { choose(env.TERMUX_API_PROVIDER_BUILTIN) }
                )
                TermuxApiModeOption(
                    selected = mode == env.TERMUX_API_PROVIDER_EXTERNAL,
                    title = stringResource(R.string.settings_termux_external_title),
                    tag = if (appInstalled) null else stringResource(R.string.android_dev_screen_install_it_first),
                    description = stringResource(R.string.settings_termux_external_desc, apiApp),
                    enabled = appInstalled || mode == env.TERMUX_API_PROVIDER_EXTERNAL,
                    onClick = { choose(env.TERMUX_API_PROVIDER_EXTERNAL) }
                )
                if (mode == env.TERMUX_API_PROVIDER_EXTERNAL && !appInstalled) {
                    Text(
                        text = stringResource(R.string.settings_dialog_the_app_isn_t_installed_termux_commands),
                        fontSize = 11.5.sp,
                        color = ai.antigem.theme.AppColors.warning
                    )
                }
            }
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp),
            colors = CardDefaults.cardColors(containerColor = cardBg),
            border = cardBorder
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                TermuxApiStatusRow(
                    title = stringResource(R.string.settings_termux_package),
                    detail = stringResource(R.string.settings_termux_package_desc),
                    installed = packageInstalled
                ) {
                    OutlinedButton(
                        onClick = { activeCommandExecution = context.getString(R.string.settings_termux_install_title) to "pkg install -y termux-api" },
                        shape = RoundedCornerShape(8.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                    ) { Text(stringResource(R.string.claude_settings_screen_install), fontSize = 12.sp, fontWeight = FontWeight.SemiBold) }
                }
                TermuxApiStatusRow(
                    title = stringResource(R.string.settings_termux_external_title),
                    detail = stringResource(R.string.settings_termux_external_status, apiApp),
                    installed = appInstalled
                ) {
                    OutlinedButton(
                        onClick = {
                            try {
                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/santoshkurmi/termux-api/releases")))
                            } catch (_: Exception) {}
                        },
                        shape = RoundedCornerShape(8.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                    ) { Text(stringResource(R.string.settings_dialog_get_the_app), fontSize = 12.sp, fontWeight = FontWeight.SemiBold) }
                }
            }
        }
    }

    activeCommandExecution?.let { (title, cmd) ->
        CommandExecutionDialog(
            title = title,
            command = cmd,
            onDismiss = {
                activeCommandExecution = null
                // a package just installed: its own libexec/termux-api is moved aside and AntiGem's put back
                scope.launch(Dispatchers.IO) { env.ensureTermuxApiDispatcher(context) }
            }
        )
    }
}

/** One choice of the Termux:API page: radio button, title (with an optional tag) and what it does. */
@Composable
private fun TermuxApiModeOption(
    selected: Boolean,
    title: String,
    tag: String?,
    description: String,
    enabled: Boolean,
    onClick: () -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .alpha(if (enabled) 1f else 0.55f)
            .clickable(enabled = enabled, onClick = onClick),
        shape = RoundedCornerShape(10.dp),
        color = if (selected) AppColors.primary.copy(alpha = 0.12f) else MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, if (selected) AppColors.primary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f))
    ) {
        Row(modifier = Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            RadioButton(selected = selected, onClick = onClick, enabled = enabled, colors = RadioButtonDefaults.colors(selectedColor = AppColors.primary))
            Spacer(modifier = Modifier.width(8.dp))
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(title, fontWeight = FontWeight.Bold, fontSize = 13.5.sp, color = MaterialTheme.colorScheme.onSurface)
                    if (tag != null) {
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(tag, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = AppColors.primary)
                    }
                }
                Text(description, fontSize = 11.5.sp, lineHeight = 15.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** Installed or not, with an action ([action]) shown only when it isn't. */
@Composable
private fun TermuxApiStatusRow(title: String, detail: String, installed: Boolean, action: @Composable () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface)
            Text(detail, fontSize = 11.5.sp, lineHeight = 15.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(
                if (installed) stringResource(R.string.claude_settings_screen_installed) else stringResource(R.string.android_dev_screen_not_installed),
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (installed) QuotaGreen else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (!installed) {
            Spacer(modifier = Modifier.width(10.dp))
            action()
        }
    }
}

