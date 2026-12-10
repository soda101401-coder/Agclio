@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package ai.antigem.ui.settings

import ai.antigem.ui.designsystem.SettingsRowItem
import ai.antigem.ui.designsystem.SettingsRowList

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.ui.designsystem.DsIconKind
import android.Manifest
import android.content.ComponentName
import android.content.Context
import androidx.annotation.StringRes
import ai.antigem.theme.AppColors
import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalResources
import ai.antigem.ui.components.bouncyVerticalScroll
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsRadioButton
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.designsystem.DsSlidingSelector
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsHintBanner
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
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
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
import ai.antigem.theme.AntiGemDesign


/** Settings root: summaries describe the actual selected runtime and app preferences. */
@Composable
internal fun MainSettingsMenuScreen(
    authPrefs: AuthPreferences,
    cardBg: Color,
    scrollState: androidx.compose.foundation.ScrollState,
    enabledAgents: Set<ai.antigem.domain.model.AgentKind>,
    onNavigate: (SettingsSection) -> Unit
) {
    val useSshTerminal by authPrefs.useSshTerminal.collectAsState(initial = false)
    MainSettingsMenu(currentSettingsRuntimeLabel(), useSshTerminal, cardBg, scrollState, enabledAgents, onNavigate)
}

/** Both runtime and terminal summaries use the selected environment, not AGY connection state. */
@Composable
internal fun currentSettingsRuntimeLabel(): String {
    val context = LocalContext.current
    val runtime by remember(context) { ai.antigem.data.local.RuntimeEnvironments.observeCurrent(context) }
        .collectAsState(initial = ai.antigem.data.local.RuntimeEnvironments.current(context))
    return when {
        AuthPreferences.currentRemoteMode && AuthPreferences.currentRemoteTunnel -> stringResource(R.string.agclio_ui_runtime_tunnel)
        AuthPreferences.currentRemoteMode -> stringResource(R.string.agclio_ui_runtime_server)
        runtime.identity.type == ai.antigem.data.local.RuntimeEnvironmentType.TERMUX -> "Termux"
        runtime.identity.type == ai.antigem.data.local.RuntimeEnvironmentType.UBUNTU_CHROOT -> "Ubuntu chroot"
        runtime.identity.type == ai.antigem.data.local.RuntimeEnvironmentType.INDEPENDENT_LINUX -> runtime.id.substringAfterLast(':')
        else -> "Android"
    }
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
    onOpenLocalTerminal: () -> Unit = {},
    onManageChroot: (String?) -> Unit,
    backRequest: Int = 0,
    onNavigateBack: () -> Unit = {}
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
            if (hubUrl.isNotBlank()) {
                authPrefs.saveAgyHubUrl(hubUrl.trim())
                agyBackend.agyHubClient.clearCsrfToken()
            }
            if (bridgeUrl.isNotBlank()) authPrefs.saveAgyBridgeHttpUrl(bridgeUrl.trim())
        },
        onInstallTermux = onInstallTermux,
        onOpenLocalTerminal = onOpenLocalTerminal,
        onManageChroot = onManageChroot,
        backRequest = backRequest,
        onNavigateBack = onNavigateBack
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
    val context = LocalContext.current
    val acpMode = !ai.antigem.data.preferences.AuthPreferences.currentRemoteMode &&
        ai.antigem.data.agent.acp.AcpPreferences.get(context).selection(ai.antigem.domain.model.AgentKind.AGY) == "acp"
    LaunchedEffect(acpMode) {
        if (!acpMode) ai.antigem.data.local.LocalServerManager.ensureAgyHubStarted(context)
    }
    Column(
        Modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState()).navigationBarsPadding().padding(SettingsDesign.PageGutter),
        verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.md)
    ) {
        if (!acpMode) ai.antigem.ui.agents.AgyCliCard()
        if (acpMode) {
            ai.antigem.ui.agents.AgyAcpAccountPage(embedded = true)
        } else {
            ai.antigem.ui.agents.AgyAccountCard(
                agyStatus,
                agyAuth,
                onSignOut = { agyBackend.logoutFromAgyHub() },
                onCancelSignIn = { agyBackend.cancelAgyLogin() }
            )
            ai.antigem.ui.agents.AgyAccountsCard(agyStatus, agyAuth)
            if (!ai.antigem.data.preferences.AuthPreferences.currentRemoteMode) {
                SettingsSection(title = "AGY Hub") {
                    SettingsContentCard {
                        AgyHubOwnerControls()
                    }
                }
            }
        }
    }
}

/**
 * The main settings page: grouped rows with concise self-explanatory subtitles.
 * Antigravity and Claude Code are one row each that open their own page.
 */
@Composable
private fun MainSettingsMenu(
    runtimeLabel: String,
    useSshTerminal: Boolean,
    cardBg: Color,
    scrollState: androidx.compose.foundation.ScrollState,
    enabledAgents: Set<ai.antigem.domain.model.AgentKind>,
    onNavigate: (SettingsSection) -> Unit
) {
    val c = ai.antigem.theme.AppColors
    val context = LocalContext.current
    val resources = LocalResources.current
    fun row(section: SettingsSection, icon: ImageVector, tint: Color, value: String? = null, valueColor: Color? = null) =
        SettingsRowItem(
            icon = icon,
            tint = tint,
            title = resources.getString(section.titleRes),
            value = value,
            valueColor = valueColor
        ) { onNavigate(section) }

    val agentRowTint = MaterialTheme.colorScheme.primary
    fun agentRow(kind: ai.antigem.domain.model.AgentKind, section: SettingsSection): SettingsRowItem {
        val on = kind in enabledAgents
        return SettingsRowItem(
            icon = DsIconKind.Agent.vector,
            tint = agentRowTint,
            title = resources.getString(section.titleRes),
            value = if (on) resources.getString(R.string.agclio_agent_enabled) else resources.getString(R.string.agclio_agent_disabled),
            valueColor = if (on) QuotaGreen else null,
            leading = { ai.antigem.ui.components.AgentBrandLogo(kind, size = 24.dp) }
        ) { onNavigate(section) }
    }

    val acpProviders by remember(context) { ai.antigem.data.agent.acp.AcpPreferences.get(context).providers }.collectAsState()
    val memoryEnabled by ai.antigem.data.memory.AgentMemory.enabled.collectAsState()
    val deviceTools = rememberDeviceToolRows(onNavigate)
    val githubRow = rememberGitHubRow(onNavigate)
    val apiMode = if (ai.antigem.data.local.LocalEnvironmentManager.getTermuxApiProvider(context) ==
        ai.antigem.data.local.LocalEnvironmentManager.TERMUX_API_PROVIDER_EXTERNAL
    ) stringResource(R.string.settings_termux_api_app) else stringResource(R.string.custom_slash_commands_screen_built_in)

    SettingsRowList(
        scrollState = scrollState,
        cardBg = cardBg,
        edgeToEdgeBottom = true,
        groupLabels = listOf(
            stringResource(R.string.settings_group_personal),
            stringResource(R.string.settings_group_agents),
            stringResource(R.string.settings_group_environment),
            stringResource(R.string.settings_group_tools),
            stringResource(R.string.settings_group_system)
        ),
        groups = listOf(
            // 1. Personalization
            listOf(
                row(SettingsSection.APPEARANCE, DsIconKind.Appearance.vector, c.accentIndigo, ai.antigem.theme.ThemeManager.current.name),
                row(SettingsSection.CHAT, DsIconKind.Chat.vector, c.accentAlt)
            ),
            // 2. Agents: direct 1-tap access to each agent + shared agent capabilities
            listOf(
                agentRow(ai.antigem.domain.model.AgentKind.AGY, SettingsSection.ANTIGRAVITY),
                agentRow(ai.antigem.domain.model.AgentKind.CLAUDE, SettingsSection.CLAUDE),
                agentRow(ai.antigem.domain.model.AgentKind.CODEX, SettingsSection.CODEX),
                agentRow(ai.antigem.domain.model.AgentKind.OPENCODE, SettingsSection.OPENCODE),
                agentRow(ai.antigem.domain.model.AgentKind.DSH, SettingsSection.DSH),
                SettingsRowItem(
                    DsRoundedIcons.Hub,
                    c.info,
                    "Paseo",
                    if (ai.antigem.data.agent.paseo.PaseoConnectionPreferences(context).load().enabled) "已启用" else "已禁用",
                    leading = { ai.antigem.ui.components.BrandLogo(ai.antigem.ui.components.BrandMarks.PASEO, size = 24.dp) }
                ) { onNavigate(SettingsSection.PASEO) },
                SettingsRowItem(DsRoundedIcons.Hub, MaterialTheme.colorScheme.primary, "自定义 ACP",
                    acpProviders.size.takeIf { it > 0 }?.let { "$it 个提供商" }) { onNavigate(SettingsSection.AGENTS) },
                row(SettingsSection.GLOBAL_CONTEXT, DsRoundedIcons.Context, c.accentAlt),
                SettingsRowItem(
                    icon = DsRoundedIcons.Memory,
                    tint = c.accentAlt,
                    title = resources.getString(SettingsSection.AGENT_MEMORY.titleRes),
                    trailing = {
                        ai.antigem.ui.designsystem.DsSwitch(
                            checked = memoryEnabled,
                            onCheckedChange = { ai.antigem.data.memory.AgentMemory.setEnabled(it) }
                        )
                    }
                ) { onNavigate(SettingsSection.AGENT_MEMORY) },
                row(SettingsSection.EXTENSIONS, DsIconKind.Extensions.vector, c.accentAlt),
                row(SettingsSection.SLASH_COMMANDS, DsRoundedIcons.Slash, c.accentAlt)
            ),
            // 3. Runtime environment (Termux / Linux / Chroot / SSH & Terminal)
            listOf(
                row(SettingsSection.SERVERS, DsIconKind.Runtime.vector, c.info, runtimeLabel),
                row(
                    SettingsSection.TERMINAL,
                    DsIconKind.Terminal.vector,
                    c.accentIndigo,
                    if (useSshTerminal || ai.antigem.data.preferences.AuthPreferences.currentRemoteMode) "SSH" else stringResource(R.string.settings_local)
                )
            ),
            // 4. Tools: flat direct access without an extra Developer Tools wrapper
            listOfNotNull(
                row(SettingsSection.SHARED_TOOLS, DsRoundedIcons.Download, c.accentTeal),
                githubRow,
                deviceTools.automation,
                deviceTools.adb,
                if (!chrootRunsPhone()) {
                    row(SettingsSection.TERMUX_API, DsRoundedIcons.Cable, AppColors.accentTeal, apiMode)
                } else null
            ),
            // 5. System (data security & about)
            listOf(
                row(SettingsSection.DATA_SECURITY, DsIconKind.Security.vector, c.success),
                SettingsRowItem(
                    DsIconKind.About.vector, c.accentAlt, resources.getString(SettingsSection.ABOUT.titleRes),
                    "v${ai.antigem.data.preferences.AppBuildConfig.versionName}",
                    leading = { ai.antigem.ui.components.AppIconImage(contentDescription = null,
                        modifier = Modifier.size(24.dp).clip(RoundedCornerShape(AntiGemDesign.radii.xs))) }
                ) { onNavigate(SettingsSection.ABOUT) }
            )
        )
    )
}

/** Antigravity's own page: its MCP servers, skills & plugins, and commands & permissions. */
@Composable
internal fun AntigravitySettingsMenu(
    securityManager: ai.antigem.data.agent.agy.AgySecuritySettingsManager,
    mcpManager: ai.antigem.data.agent.agy.AgyMcpManager,
    cardBg: Color,
    header: (@Composable () -> Unit)? = null,
    onNavigate: (SettingsSection) -> Unit
) {
    val context = LocalContext.current
    val nativeSettings = usesNativeAgySettings()
    val acpPreferences = remember(context) { ai.antigem.data.agent.acp.AcpPreferences.get(context) }
    val fullAccess by acpPreferences.agyFullAccessState.collectAsState()
    val hubSettings by securityManager.globalSecuritySettings.collectAsState()
    val commandAutoExecutionPolicy = hubSettings?.autoExecutionPolicy.orEmpty()
    val mcpServers = if (nativeSettings) emptyList() else mcpManager.mcpServers.collectAsState().value
    val mcpOrigin = if (nativeSettings) null else mcpManager.mcpReadOrigin.collectAsState().value
    val c = ai.antigem.theme.AppColors
    val activeMcp = mcpServers.count { it.isEnabled }
    val (mcpValue, mcpColor) = when {
        nativeSettings || mcpOrigin != mcpManager.readOrigin() -> null to null
        mcpServers.isEmpty() -> stringResource(R.string.claude_providers_page_none) to null
        activeMcp > 0 -> stringResource(R.string.settings_active_count, activeMcp) to QuotaGreen
        else -> stringResource(R.string.open_code_providers_page_all_off) to c.warning
    }
    val (policyValue, policyColor) = when {
        nativeSettings && fullAccess -> "跳过工具审批" to c.warning
        nativeSettings -> "默认策略" to null
        hubSettings == null -> "未连接" to null
        commandAutoExecutionPolicy == "CASCADE_COMMANDS_AUTO_EXECUTION_EAGER" -> stringResource(R.string.settings_auto_run) to QuotaGreen
        commandAutoExecutionPolicy == "CASCADE_COMMANDS_AUTO_EXECUTION_AUTO" -> stringResource(R.string.settings_smart_safety) to c.accentTeal
        commandAutoExecutionPolicy == "CASCADE_COMMANDS_AUTO_EXECUTION_OFF" -> stringResource(R.string.settings_ask_first) to c.warning
        else -> "未知策略" to null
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
        header = header,
        groupLabels = listOf(stringResource(R.string.settings_group_account_service), stringResource(R.string.settings_group_execution), stringResource(R.string.settings_group_extensions), stringResource(R.string.settings_group_cloud)),
        groups = listOf(
            listOf(
                SettingsRowItem(DsRoundedIcons.Terminal, AppColors.info, stringResource(SettingsSection.AGY_CLI.titleRes), cliValue, cliColor,
                    leading = { ai.antigem.ui.components.AgentBrandLogo(ai.antigem.domain.model.AgentKind.AGY, size = 24.dp) }
                ) { onNavigate(SettingsSection.AGY_CLI) }
            ),
            listOf(
                SettingsRowItem(DsRoundedIcons.Security, c.warning, stringResource(SettingsSection.COMMANDS.titleRes), policyValue, policyColor) {
                    onNavigate(SettingsSection.COMMANDS)
                }
            ),
            listOf(
                SettingsRowItem(DsRoundedIcons.Mcp, AppColors.info, stringResource(SettingsSection.MCP.titleRes), mcpValue, mcpColor) { onNavigate(SettingsSection.MCP) },
                SettingsRowItem(DsRoundedIcons.Skills, c.accentAlt, stringResource(SettingsSection.SKILLS_PLUGINS.titleRes)) { onNavigate(SettingsSection.SKILLS_PLUGINS) }
            ),
            listOf(
                SettingsRowItem(DsRoundedIcons.Cloud, AppColors.info, stringResource(SettingsSection.AGY_CLOUD.titleRes),
                    if (cloudOn) stringResource(R.string.settings_on) else stringResource(R.string.settings_off), if (cloudOn) QuotaGreen else null) { onNavigate(SettingsSection.AGY_CLOUD) }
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
        if (ai.antigem.data.local.RuntimeEnvironments.current(context).isInstalled ||
            ai.antigem.data.preferences.AuthPreferences.currentRemoteMode
        ) {
            ai.antigem.data.github.GitHubManager.refreshIfStale()
        }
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
        DsRoundedIcons.Branch,
        c.accentAlt,
        stringResource(SettingsSection.GITHUB.titleRes),
        value,
        color,
        leading = {
            ai.antigem.ui.components.BrandLogo(
                spec = ai.antigem.ui.components.BrandMarks.forProvider("github", "GitHub"),
                size = 22.dp,
                tone = ai.antigem.ui.components.BrandLogoTone.BrandColor
            )
        }
    ) {
        onNavigate(SettingsSection.GITHUB)
    }
}

/** The ADB Connect and Android Automation rows of the main settings page, with their live state. */
internal class DeviceToolRows(val adb: SettingsRowItem, val automation: SettingsRowItem)

@Composable
internal fun rememberDeviceToolRows(onNavigate: (SettingsSection) -> Unit): DeviceToolRows {
    val context = LocalContext.current
    LaunchedEffect(Unit) {
        ai.antigem.data.adb.AdbConnectManager.init(context)
        if (ai.antigem.data.local.RuntimeEnvironments.current(context).isInstalled ||
            ai.antigem.data.preferences.AuthPreferences.currentRemoteMode
        ) {
            ai.antigem.data.adb.AdbConnectManager.refresh()
        }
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
            DsRoundedIcons.Device, c.accentTeal, stringResource(SettingsSection.ADB_CONNECT.titleRes),
            when {
                connected != null -> stringResource(R.string.connection_status_connected)
                adb.adbInstalled == false -> stringResource(R.string.android_dev_screen_not_installed)
                else -> null
            },
            if (connected != null) QuotaGreen else if (adb.adbInstalled == false) c.warning else null
        ) { onNavigate(SettingsSection.ADB_CONNECT) },
        automation = SettingsRowItem(
            DsRoundedIcons.Touch, c.accentAlt, stringResource(SettingsSection.ANDROID_AUTOMATION.titleRes),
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

    Column(Modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState()).navigationBarsPadding().padding(SettingsDesign.PageGutter),
        verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)) {
        SettingsGroupCard(color = cardBg) {
            Column(Modifier.padding(SettingsDesign.PageGutter), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("命令处理方式", style = AntiGemDesign.typography.rowTitle)
                DsSlidingSelector(
                    options = listOf(
                        DsSegmentOption(env.TERMUX_API_PROVIDER_BUILTIN, stringResource(R.string.custom_slash_commands_screen_built_in)),
                        DsSegmentOption(env.TERMUX_API_PROVIDER_EXTERNAL, "独立应用", enabled = appInstalled || mode == env.TERMUX_API_PROVIDER_EXTERNAL)
                    ), selected = mode, onSelect = { selected ->
                        if (selected == env.TERMUX_API_PROVIDER_BUILTIN || appInstalled) choose(selected)
                    }, modifier = Modifier.fillMaxWidth(), style = DsSlidingSelectorStyle.HighContrast, equalWidth = true
                )
                Hint(if (mode == env.TERMUX_API_PROVIDER_BUILTIN) stringResource(R.string.settings_termux_builtin_desc)
                    else stringResource(R.string.settings_termux_external_desc, apiApp))
                if (mode == env.TERMUX_API_PROVIDER_EXTERNAL && !appInstalled) {
                    DsHintBanner(text = stringResource(R.string.settings_dialog_the_app_isn_t_installed_termux_commands), tone = DsStatusTone.WARNING)
                }
            }
        }
        SettingsSectionTitle("安装状态")
        DevToolMenu(listOf(
            DevToolEntry("termux-api", DsRoundedIcons.Terminal, if (packageInstalled) "已安装" else "未安装",
                packageInstalled, statusOnly = packageInstalled) {
                activeCommandExecution = context.getString(R.string.settings_termux_install_title) to "pkg install -y termux-api"
            },
            DevToolEntry("Termux:API 独立应用", DsRoundedIcons.Device, if (appInstalled) "已安装" else "未安装",
                appInstalled, statusOnly = appInstalled) {
                try { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/soda101401-coder/Agclio/releases"))) }
                catch (_: Exception) {}
            }
        ), cardBg)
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
